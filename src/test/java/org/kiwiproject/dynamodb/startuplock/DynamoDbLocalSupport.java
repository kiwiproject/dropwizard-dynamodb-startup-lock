package org.kiwiproject.dynamodb.startuplock;

import static java.util.Objects.nonNull;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.dynamodb.services.local.main.ServerRunner;
import software.amazon.dynamodb.services.local.server.DynamoDBProxyServer;

import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * One embedded, in-memory DynamoDB Local (no Docker required) shared by all tests in the JVM. It is stopped by a
 * shutdown hook. Each test class creates its own uniquely named table.
 */
final class DynamoDbLocalSupport {

    private static final int PORT = freePort();
    private static final DynamoDBProxyServer SERVER = startServer();

    private DynamoDbLocalSupport() {
    }

    private static DynamoDBProxyServer startServer() {
        try {
            var server = ServerRunner.createServerFromCommandLineArgs(
                    new String[]{"-inMemory", "-port", String.valueOf(PORT)});
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    server.stop();
                } catch (Exception ignored) {
                    // shutting down anyway
                }
            }));
            return server;
        } catch (Exception e) {
            throw new IllegalStateException("Unable to start DynamoDB Local", e);
        }
    }

    static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static DynamoDbClient newClient() {
        return newClient(PORT);
    }

    /** Same short timeouts as the bundle's default client. Port can be one that nothing listens on. */
    static DynamoDbClient newClient(int port) {
        return DynamoDbClient.builder()
                .endpointOverride(URI.create("http://localhost:" + port))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(2))
                        .apiCallTimeout(Duration.ofSeconds(5))
                        .build())
                .build();
    }

    /** Creates a uniquely named lock table (String partition key "key", no sort key) and returns its name. */
    static String createLockTable() {
        var tableName = "startup-locks-" + UUID.randomUUID();
        try (var dynamoDb = newClient()) {
            dynamoDb.createTable(CreateTableRequest.builder()
                    .tableName(tableName)
                    .keySchema(KeySchemaElement.builder().attributeName("key").keyType(KeyType.HASH).build())
                    .attributeDefinitions(AttributeDefinition.builder()
                            .attributeName("key").attributeType(ScalarAttributeType.S).build())
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .build());
        }
        return tableName;
    }

    static boolean lockRowExists(DynamoDbClient dynamoDb, String tableName, String lockKey) {
        var response = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(Map.of("key", AttributeValue.builder().s(lockKey).build()))
                .consistentRead(true)
                .build());
        return response.hasItem() && !response.item().isEmpty();
    }

    static boolean serverIsRunning() {
        return nonNull(SERVER);
    }
}
