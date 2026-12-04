package io.floci.aws.services.glue.iceberg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3tables.S3TablesService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The Iceberg REST catalog Amazon S3 Tables serves at {@code /iceberg}: the warehouse is a table bucket's ARN, and the
 * path prefix that ARN URL-encoded. The bucket's namespaces and tables are its own ({@link S3TablesIcebergStore}), in
 * the Region and account its ARN names, and every operation is {@link GlueIcebergCatalog}'s, which checks and writes
 * commits for AWS Glue's endpoint too.
 *
 * <p>S3 Tables decides where a table lives and deletes its data with it, so a create is never staged and a drop always
 * purges; a request asking otherwise is refused rather than half served.
 */
@ApplicationScoped
public class S3TablesIcebergCatalog {

    static final String SINGLE_LEVEL_NAMESPACES = "Amazon S3 Tables supports single-level namespaces only";

    private static final String S3TABLES = "s3tables";
    private static final String BUCKET_RESOURCE = "bucket/";
    /** The REST routes the endpoint answers, as {@code GetConfig}'s {@code endpoints} names them. */
    private static final List<String> ENDPOINTS = List.of(
            "GET /v1/{prefix}/namespaces",
            "POST /v1/{prefix}/namespaces",
            "GET /v1/{prefix}/namespaces/{namespace}",
            "DELETE /v1/{prefix}/namespaces/{namespace}",
            "GET /v1/{prefix}/namespaces/{namespace}/tables",
            "POST /v1/{prefix}/namespaces/{namespace}/tables",
            "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}",
            "HEAD /v1/{prefix}/namespaces/{namespace}/tables/{table}",
            "POST /v1/{prefix}/namespaces/{namespace}/tables/{table}",
            "DELETE /v1/{prefix}/namespaces/{namespace}/tables/{table}");

    private final GlueIcebergCatalog catalog;
    private final S3TablesService s3Tables;
    private final ObjectMapper mapper;

    @Inject
    public S3TablesIcebergCatalog(GlueIcebergCatalog catalog, S3TablesService s3Tables, ObjectMapper mapper) {
        this.catalog = catalog;
        this.s3Tables = s3Tables;
        this.mapper = mapper;
    }

    /** The configuration of the table bucket {@code warehouse} names: its URL-encoded ARN as the prefix. */
    ObjectNode config(String warehouse) {
        if (warehouse == null || warehouse.isBlank()) {
            throw IcebergRestException.badRequest("The warehouse is required: the ARN of a table bucket");
        }
        AwsArnUtils.Arn bucket = existingBucket(bucketArn(warehouse));
        ObjectNode config = mapper.createObjectNode();
        config.putObject("defaults");
        config.putObject("overrides").put("prefix", URLEncoder.encode(bucket.toString(), StandardCharsets.UTF_8));
        ArrayNode endpoints = config.putArray("endpoints");
        ENDPOINTS.forEach(endpoints::add);
        return config;
    }

    ObjectNode listNamespaces(String prefix, String parent) {
        return catalog.listNamespaces(store(prefix), SINGLE_LEVEL_NAMESPACES, parent);
    }

    ObjectNode createNamespace(String prefix, JsonNode request) {
        return catalog.createNamespace(store(prefix), SINGLE_LEVEL_NAMESPACES, request);
    }

    ObjectNode loadNamespace(String prefix, String namespace) {
        return catalog.loadNamespace(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    void dropNamespace(String prefix, String namespace) {
        catalog.dropNamespace(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    ObjectNode listTables(String prefix, String namespace) {
        return catalog.listTables(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    ObjectNode createTable(String prefix, String namespace, JsonNode request) {
        IcebergCatalogStore store = store(prefix);
        if (request.path("stage-create").asBoolean(false)) {
            throw IcebergRestException.badRequest("Amazon S3 Tables does not support staged table creation "
                    + "(stage-create): create the table, then commit to it");
        }
        return catalog.createTable(store, SINGLE_LEVEL_NAMESPACES, namespace, request);
    }

    ObjectNode loadTable(String prefix, String namespace, String table, String snapshots) {
        return catalog.loadTable(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace, table, snapshots);
    }

    void tableExists(String prefix, String namespace, String table) {
        catalog.tableExists(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace, table);
    }

    ObjectNode commitTable(String prefix, String namespace, String table, JsonNode request) {
        return catalog.commitTable(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace, table, request);
    }

    /** Drops the table with its data and metadata, as S3 Tables' DeleteTable does; only a purge asks for that. */
    void dropTable(String prefix, String namespace, String table, String purgeRequested) {
        IcebergCatalogStore store = store(prefix);
        if (!Boolean.parseBoolean(purgeRequested)) {
            throw IcebergRestException.badRequest("Amazon S3 Tables deletes a table's data with the table: drop it "
                    + "with purgeRequested=true");
        }
        catalog.dropTable(store, SINGLE_LEVEL_NAMESPACES, namespace, table);
    }

    /** The store of the table bucket a request's {@code {prefix}}, its URL-encoded ARN, names. */
    private IcebergCatalogStore store(String prefix) {
        AwsArnUtils.Arn bucket = existingBucket(prefixArn(prefix));
        return new S3TablesIcebergStore(s3Tables, bucket.toString(), bucket.region());
    }

    /** The table bucket ARN a path's {@code {prefix}} encodes. */
    static AwsArnUtils.Arn prefixArn(String prefix) {
        try {
            return bucketArn(URLDecoder.decode(prefix, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw notABucket(prefix);
        }
    }

    /** The table bucket ARN {@code value} is, refused when it is no table bucket's ARN. */
    static AwsArnUtils.Arn bucketArn(String value) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(value);
        } catch (IllegalArgumentException e) {
            throw notABucket(value);
        }
        String bucket = arn.resource().startsWith(BUCKET_RESOURCE)
                ? arn.resource().substring(BUCKET_RESOURCE.length()) : "";
        if (!S3TABLES.equals(arn.service()) || arn.region().isBlank() || arn.accountId().isBlank()
                || bucket.isEmpty() || bucket.indexOf('/') >= 0) {
            throw notABucket(value);
        }
        return arn;
    }

    /** {@code bucket}, once S3 Tables holds it for the caller; an Iceberg error otherwise. */
    private AwsArnUtils.Arn existingBucket(AwsArnUtils.Arn bucket) {
        try {
            s3Tables.getTableBucket(bucket.toString(), bucket.region());
        } catch (AwsException e) {
            if ("NotFoundException".equals(e.getErrorCode())) {
                throw new IcebergRestException(404, "NoSuchWarehouseException",
                        "Table bucket does not exist: " + bucket);
            }
            throw e;
        }
        return bucket;
    }

    private static IcebergRestException notABucket(String value) {
        return IcebergRestException.badRequest("Not a table bucket ARN: " + value);
    }
}
