/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.paimon.table.system;

import org.apache.paimon.casting.CastExecutor;
import org.apache.paimon.casting.CastExecutors;
import org.apache.paimon.data.BinaryRow;
import org.apache.paimon.data.BinaryString;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.data.InternalRow;
import org.apache.paimon.data.LazyGenericRow;
import org.apache.paimon.disk.IOManager;
import org.apache.paimon.fs.FileIO;
import org.apache.paimon.io.DataFileMeta;
import org.apache.paimon.io.DataFileMetaSerializer;
import org.apache.paimon.io.DataFilePathFactory;
import org.apache.paimon.predicate.LeafPredicate;
import org.apache.paimon.predicate.LeafPredicateExtractor;
import org.apache.paimon.predicate.Predicate;
import org.apache.paimon.reader.RecordReader;
import org.apache.paimon.schema.SchemaManager;
import org.apache.paimon.schema.TableSchema;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.table.ReadonlyTable;
import org.apache.paimon.table.Table;
import org.apache.paimon.table.source.DataSplit;
import org.apache.paimon.table.source.InnerTableRead;
import org.apache.paimon.table.source.InnerTableScan;
import org.apache.paimon.table.source.ReadOnceTableScan;
import org.apache.paimon.table.source.Split;
import org.apache.paimon.table.source.StreamDataTableScan;
import org.apache.paimon.table.source.TableRead;
import org.apache.paimon.table.source.snapshot.SnapshotReader;
import org.apache.paimon.types.BigIntType;
import org.apache.paimon.types.DataField;
import org.apache.paimon.types.IntType;
import org.apache.paimon.types.RowType;
import org.apache.paimon.utils.IteratorRecordReader;
import org.apache.paimon.utils.PartitionPredicateHelper;
import org.apache.paimon.utils.ProjectedRow;
import org.apache.paimon.utils.RowDataToObjectArrayConverter;
import org.apache.paimon.utils.SerializationUtils;

import org.apache.paimon.shade.guava30.com.google.common.collect.Iterators;

import javax.annotation.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.apache.paimon.catalog.Identifier.SYSTEM_TABLE_SPLITTER;

/**
 * A {@link Table} for showing key ranges and file path information for each data file, supporting
 * diagnosis of data distribution and Global Index (PIP-41) coverage.
 */
public class FileKeyRangesTable implements ReadonlyTable {

    private static final long serialVersionUID = 1L;

    public static final String FILE_KEY_RANGES = "file_key_ranges";

    public static final RowType TABLE_TYPE =
            new RowType(
                    Arrays.asList(
                            new DataField(0, "partition", SerializationUtils.newStringType(true)),
                            new DataField(1, "bucket", new IntType(false)),
                            new DataField(2, "file_path", SerializationUtils.newStringType(false)),
                            new DataField(
                                    3, "file_format", SerializationUtils.newStringType(false)),
                            new DataField(4, "schema_id", new BigIntType(false)),
                            new DataField(5, "level", new IntType(false)),
                            new DataField(6, "record_count", new BigIntType(false)),
                            new DataField(7, "file_size_in_bytes", new BigIntType(false)),
                            new DataField(8, "min_key", SerializationUtils.newStringType(true)),
                            new DataField(9, "max_key", SerializationUtils.newStringType(true)),
                            new DataField(10, "first_row_id", new BigIntType(true)),
                            new DataField(
                                    11, "meta_binary", SerializationUtils.newBytesType(true))));

    private final FileStoreTable storeTable;

    public FileKeyRangesTable(FileStoreTable storeTable) {
        this.storeTable = storeTable;
    }

    @Override
    public String name() {
        return storeTable.name() + SYSTEM_TABLE_SPLITTER + FILE_KEY_RANGES;
    }

    @Override
    public RowType rowType() {
        return TABLE_TYPE;
    }

    @Override
    public List<String> primaryKeys() {
        return Collections.singletonList("file_path");
    }

    @Override
    public FileIO fileIO() {
        return storeTable.fileIO();
    }

    @Override
    public InnerTableScan newScan() {
        return new FileKeyRangesScan(storeTable);
    }

    @Override
    public StreamDataTableScan newStreamScan() {
        return storeTable.newStreamScan();
    }

    @Override
    public InnerTableRead newRead() {
        return new FileKeyRangesRead(storeTable.schemaManager(), storeTable);
    }

    @Override
    public Table copy(Map<String, String> dynamicOptions) {
        return new FileKeyRangesTable(storeTable.copy(dynamicOptions));
    }

    private static class FileKeyRangesScan extends ReadOnceTableScan {

        @Nullable private LeafPredicate partitionPredicate;
        @Nullable private LeafPredicate bucketPredicate;
        @Nullable private LeafPredicate levelPredicate;

        private final FileStoreTable fileStoreTable;

        public FileKeyRangesScan(FileStoreTable fileStoreTable) {
            this.fileStoreTable = fileStoreTable;
        }

        @Override
        public InnerTableScan withFilter(Predicate pushdown) {
            if (pushdown == null) {
                return this;
            }

            Map<String, LeafPredicate> leafPredicates =
                    pushdown.visit(LeafPredicateExtractor.INSTANCE);
            this.partitionPredicate = leafPredicates.get("partition");
            this.bucketPredicate = leafPredicates.get("bucket");
            this.levelPredicate = leafPredicates.get("level");
            return this;
        }

        @Override
        public Plan innerPlan() {
            InnerTableScan scan = fileStoreTable.newScan();
            if (bucketPredicate != null) {
                scan =
                        scan.withBucketFilter(
                                bucket -> bucketPredicate.test(GenericRow.of(null, bucket)));
            }
            if (levelPredicate != null) {
                scan =
                        scan.withLevelFilter(
                                level ->
                                        levelPredicate.test(
                                                GenericRow.of(
                                                        null, null, null, null, null, level)));
            }

            if (partitionPredicate != null) {
                // Get all partitions and apply predicate
                SnapshotReader snapshotReader = fileStoreTable.newSnapshotReader();
                List<String> partitionKeys = fileStoreTable.partitionKeys();
                RowType partitionType = fileStoreTable.schema().logicalPartitionType();
                boolean hasResults =
                        PartitionPredicateHelper.applyPartitionFilter(
                                snapshotReader, partitionPredicate, partitionKeys, partitionType);
                if (!hasResults) {
                    return Collections::emptyList;
                }

                List<BinaryRow> partitions = snapshotReader.partitions();
                scan = scan.withPartitionFilter(partitions);
            }

            return scan.plan();
        }
    }

    private static class FileKeyRangesRead implements InnerTableRead {

        private final SchemaManager schemaManager;

        private final FileStoreTable storeTable;

        private final DataFileMetaSerializer dataFileMetaSerializer;

        private RowType readType;

        private FileKeyRangesRead(SchemaManager schemaManager, FileStoreTable fileStoreTable) {
            this.schemaManager = schemaManager;
            this.storeTable = fileStoreTable;
            this.dataFileMetaSerializer = new DataFileMetaSerializer();
        }

        @Override
        public InnerTableRead withFilter(Predicate predicate) {
            // TODO
            return this;
        }

        @Override
        public InnerTableRead withReadType(RowType readType) {
            this.readType = readType;
            return this;
        }

        @Override
        public TableRead withIOManager(IOManager ioManager) {
            return this;
        }

        @Override
        public RecordReader<InternalRow> createReader(Split split) {
            if (!(split instanceof DataSplit)) {
                throw new IllegalArgumentException("Unsupported split: " + split.getClass());
            }

            DataSplit dataSplit = (DataSplit) split;
            @SuppressWarnings("unchecked")
            CastExecutor<InternalRow, BinaryString> partitionCastExecutor =
                    (CastExecutor<InternalRow, BinaryString>)
                            CastExecutors.resolveToString(
                                    storeTable.schema().logicalPartitionType());

            Function<Long, RowDataToObjectArrayConverter> keyConverters = createKeyConverters();

            Iterator<InternalRow> rows =
                    Iterators.transform(
                            dataSplit.dataFiles().iterator(),
                            file -> toRow(dataSplit, partitionCastExecutor, keyConverters, file));
            return buildReader(Collections.singletonList(rows).iterator());
        }

        private Function<Long, RowDataToObjectArrayConverter> createKeyConverters() {
            return new Function<Long, RowDataToObjectArrayConverter>() {
                final Map<Long, RowDataToObjectArrayConverter> keyConverterMap = new HashMap<>();

                @Override
                public RowDataToObjectArrayConverter apply(Long schemaId) {
                    return keyConverterMap.computeIfAbsent(
                            schemaId,
                            k -> {
                                TableSchema dataSchema = schemaManager.schema(schemaId);
                                RowType keysType = dataSchema.logicalTrimmedPrimaryKeysType();
                                return keysType.getFieldCount() > 0
                                        ? new RowDataToObjectArrayConverter(
                                                dataSchema.logicalTrimmedPrimaryKeysType())
                                        : new RowDataToObjectArrayConverter(
                                                dataSchema.logicalRowType());
                            });
                }
            };
        }

        private RecordReader<InternalRow> buildReader(
                Iterator<Iterator<InternalRow>> iteratorList) {
            Iterator<InternalRow> rows = Iterators.concat(iteratorList);
            if (readType != null) {
                rows =
                        Iterators.transform(
                                rows,
                                row ->
                                        ProjectedRow.from(readType, FileKeyRangesTable.TABLE_TYPE)
                                                .replaceRow(row));
            }
            return new IteratorRecordReader<>(rows);
        }

        private LazyGenericRow toRow(
                DataSplit dataSplit,
                CastExecutor<InternalRow, BinaryString> partitionCastExecutor,
                Function<Long, RowDataToObjectArrayConverter> keyConverters,
                DataFileMeta file) {
            @SuppressWarnings("unchecked")
            Supplier<Object>[] fields =
                    new Supplier[] {
                        () ->
                                dataSplit.partition() == null
                                        ? null
                                        : partitionCastExecutor.cast(dataSplit.partition()),
                        dataSplit::bucket,
                        () ->
                                BinaryString.fromString(
                                        file.externalPath()
                                                .orElse(
                                                        dataSplit.bucketPath()
                                                                + "/"
                                                                + file.fileName())),
                        () ->
                                BinaryString.fromString(
                                        DataFilePathFactory.formatIdentifier(file.fileName())),
                        file::schemaId,
                        file::level,
                        file::rowCount,
                        file::fileSize,
                        () ->
                                file.minKey().getFieldCount() <= 0
                                        ? null
                                        : BinaryString.fromString(
                                                Arrays.toString(
                                                        keyConverters
                                                                .apply(file.schemaId())
                                                                .convert(file.minKey()))),
                        () ->
                                file.maxKey().getFieldCount() <= 0
                                        ? null
                                        : BinaryString.fromString(
                                                Arrays.toString(
                                                        keyConverters
                                                                .apply(file.schemaId())
                                                                .convert(file.maxKey()))),
                        file::firstRowId,
                        () -> {
                            try {
                                return dataFileMetaSerializer.serializeToBytes(file);
                            } catch (Exception e) {
                                throw new RuntimeException("Failed to serialize DataFileMeta", e);
                            }
                        }
                    };

            return new LazyGenericRow(fields);
        }
    }
}
