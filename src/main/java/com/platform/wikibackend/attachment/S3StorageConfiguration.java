package com.platform.wikibackend.attachment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.net.URI;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "platform.wiki.storage.s3", name = "enabled", havingValue = "true")
public class S3StorageConfiguration {

    @Bean(destroyMethod = "close")
    S3Client wikiAttachmentS3Client(
            @Value("${platform.wiki.storage.s3.region}") String region,
            @Value("${platform.wiki.storage.s3.endpoint:}") String endpoint,
            @Value("${platform.wiki.storage.s3.path-style-access:false}") boolean pathStyleAccess,
            @Value("${platform.wiki.storage.s3.access-key:}") String accessKey,
            @Value("${platform.wiki.storage.s3.secret-key:}") String secretKey) {
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(region))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(pathStyleAccess)
                        .build());
        if (!endpoint.isBlank()) builder.endpointOverride(URI.create(endpoint));
        if (!accessKey.isBlank() || !secretKey.isBlank()) {
            if (accessKey.isBlank() || secretKey.isBlank()) {
                throw new IllegalArgumentException("S3 access-key와 secret-key는 함께 설정해야 합니다");
            }
            builder.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
        }
        return builder.build();
    }

    /**
     * presigned 파트 URL 서명기(WIKI-2). 저장소 클라이언트와 같은 리전·자격증명·path-style이되 endpoint는 엔진이 닿는 주소.
     * AWS 기본 endpoint(endpoint 미설정)면 SDK가 리전 endpoint로 서명한다.
     */
    @Bean(destroyMethod = "close")
    S3PartPresigner s3PartPresigner(
            @Value("${platform.wiki.storage.s3.region}") String region,
            @Value("${platform.wiki.storage.s3.endpoint:}") String endpoint,
            @Value("${platform.wiki.storage.s3.presign-endpoint:}") String presignEndpoint,
            @Value("${platform.wiki.storage.s3.path-style-access:false}") boolean pathStyleAccess,
            @Value("${platform.wiki.storage.s3.access-key:}") String accessKey,
            @Value("${platform.wiki.storage.s3.secret-key:}") String secretKey) {
        String signingEndpoint = presignEndpoint.isBlank() ? endpoint : presignEndpoint;
        software.amazon.awssdk.services.s3.presigner.S3Presigner.Builder builder =
                software.amazon.awssdk.services.s3.presigner.S3Presigner.builder()
                        .region(Region.of(region))
                        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyleAccess).build());
        URI uri = null;
        if (!signingEndpoint.isBlank()) {
            uri = URI.create(signingEndpoint);
            builder.endpointOverride(uri);
        }
        if (!accessKey.isBlank() && !secretKey.isBlank()) {
            builder.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
        }
        return new S3PartPresigner(builder.build(), uri);
    }

    @Bean
    S3AttachmentStorage s3AttachmentStorage(
            S3Client wikiAttachmentS3Client,
            @Value("${platform.wiki.storage.s3.bucket}") String bucket) {
        return new S3AttachmentStorage(wikiAttachmentS3Client, bucket);
    }
}
