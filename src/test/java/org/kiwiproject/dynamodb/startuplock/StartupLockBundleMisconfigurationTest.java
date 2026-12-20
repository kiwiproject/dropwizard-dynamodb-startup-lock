package org.kiwiproject.dynamodb.startuplock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.amazonaws.services.dynamodbv2.model.LockNotGrantedException;
import com.amazonaws.services.dynamodbv2.model.LockTableDoesNotExistException;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

class StartupLockBundleMisconfigurationTest {

    @Test
    void tableNotFound_isLikelyMisconfiguration() {
        assertAll(
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        ResourceNotFoundException.builder().message("no table").build())).isTrue(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        new LockTableDoesNotExistException("no table"))).isTrue()
        );
    }

    @Test
    void accessDenied_isLikelyMisconfiguration() {
        assertAll(
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        serviceException(400, "AccessDeniedException"))).isTrue(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        serviceException(400, "UnrecognizedClientException"))).isTrue(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        serviceException(403, "SomethingElse"))).isTrue()
        );
    }

    @Test
    void validationError_suchAsAWrongKeySchema_isLikelyMisconfiguration() {
        assertThat(StartupLockBundle.isLikelyMisconfiguration(serviceException(400, "ValidationException"))).isTrue();
    }

    @Test
    void aCauseInTheChain_isFound() {
        var wrapped = new IllegalStateException("outer", ResourceNotFoundException.builder().message("x").build());

        assertThat(StartupLockBundle.isLikelyMisconfiguration(wrapped)).isTrue();
    }

    @Test
    void outagesAndOtherFailures_areNotMisconfiguration() {
        assertAll(
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        SdkClientException.create("Unable to execute HTTP request", new IOException("refused"))))
                        .isFalse(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        ProvisionedThroughputExceededException.builder().message("throttled").build())).isFalse(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        serviceException(500, "InternalServerError"))).isFalse(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(
                        new LockNotGrantedException("nope"))).isFalse(),
                () -> assertThat(StartupLockBundle.isLikelyMisconfiguration(new RuntimeException("boom"))).isFalse()
        );
    }

    private static AwsServiceException serviceException(int statusCode, String errorCode) {
        return DynamoDbException.builder()
                .statusCode(statusCode)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(errorCode).build())
                .build();
    }
}
