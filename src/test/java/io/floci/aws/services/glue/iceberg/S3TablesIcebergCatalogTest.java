package io.floci.aws.services.glue.iceberg;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3tables.S3TablesService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How S3 Tables' Iceberg REST catalog reads its table bucket from a prefix, and what it refuses before any store. */
class S3TablesIcebergCatalogTest {

    private static final String BUCKET = "arn:aws:s3tables:us-west-2:000000000000:bucket/lake";

    private final ObjectMapper mapper = new ObjectMapper();
    private S3TablesService s3Tables;
    private GlueIcebergCatalog glueCatalog;
    private S3TablesIcebergCatalog catalog;

    @BeforeEach
    void setUp() {
        s3Tables = Mockito.mock(S3TablesService.class);
        glueCatalog = Mockito.mock(GlueIcebergCatalog.class);
        catalog = new S3TablesIcebergCatalog(glueCatalog, s3Tables, mapper);
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Test
    void aPrefixIsTheUrlEncodedArnOfATableBucket() {
        AwsArnUtils.Arn arn = S3TablesIcebergCatalog.prefixArn(encoded(BUCKET));

        assertEquals(BUCKET, arn.toString());
        assertEquals("us-west-2", arn.region());
        assertEquals("000000000000", arn.accountId());
    }

    @Test
    void aPrefixThatIsNoTableBucketArnIsABadRequest() {
        for (String prefix : new String[] {"lake", encoded(BUCKET + "/table/1234"), encoded(BUCKET.replace(
                "s3tables", "s3")), encoded("arn:aws:s3tables::000000000000:bucket/lake"), "arn%3Aaws%3A%zz"}) {
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> S3TablesIcebergCatalog.prefixArn(prefix), prefix);
            assertEquals(400, refused.code(), prefix);
            assertEquals("BadRequestException", refused.type(), prefix);
        }
    }

    @Test
    void theStoreIsTheBucketInTheRegionItsArnNames() {
        catalog.listNamespaces(encoded(BUCKET), null);

        verify(s3Tables).getTableBucket(BUCKET, "us-west-2");
        verify(glueCatalog).listNamespaces(any(S3TablesIcebergStore.class),
                eq(S3TablesIcebergCatalog.SINGLE_LEVEL_NAMESPACES), isNull());
    }

    @Test
    void anUnknownTableBucketIsNoSuchWarehouse() {
        when(s3Tables.getTableBucket(BUCKET, "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The table bucket does not exist.", 404));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.listNamespaces(encoded(BUCKET), null));

        assertEquals(404, missing.code());
        assertEquals("NoSuchWarehouseException", missing.type());
        verify(glueCatalog, never()).listNamespaces(any(IcebergCatalogStore.class), anyString(), any());
    }

    @Test
    void theConfigOfAWarehouseOverridesThePrefixWithItsEncodedArn() {
        ObjectNode config = catalog.config(BUCKET);

        assertEquals(encoded(BUCKET), config.path("overrides").path("prefix").asText());
        assertEquals("GET /v1/{prefix}/namespaces", config.path("endpoints").get(0).asText());
        config.path("endpoints").forEach(endpoint -> assertFalse(endpoint.asText().contains("rename"),
                endpoint.asText()));
        IcebergRestException none = assertThrows(IcebergRestException.class, () -> catalog.config(null));
        assertEquals(400, none.code());
    }

    @Test
    void aStagedCreateIsRefusedBeforeTheStoreCreatesAnything() throws Exception {
        IcebergRestException refused = assertThrows(IcebergRestException.class,
                () -> catalog.createTable(encoded(BUCKET), "sales",
                        mapper.readTree("{\"name\":\"orders\",\"stage-create\":true}")));

        assertEquals(400, refused.code());
        assertEquals("BadRequestException", refused.type());
        verify(glueCatalog, never()).createTable(any(IcebergCatalogStore.class), anyString(), anyString(), any());
        verify(s3Tables, never()).createTable(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void onlyAPurgeDropsATable() {
        for (String purge : new String[] {null, "false"}) {
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> catalog.dropTable(encoded(BUCKET), "sales", "orders", purge), String.valueOf(purge));
            assertEquals(400, refused.code());
        }
        verify(glueCatalog, never()).dropTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString());

        catalog.dropTable(encoded(BUCKET), "sales", "orders", "true");

        verify(glueCatalog).dropTable(any(S3TablesIcebergStore.class),
                eq(S3TablesIcebergCatalog.SINGLE_LEVEL_NAMESPACES), eq("sales"), eq("orders"));
    }
}
