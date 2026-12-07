package no.fint.betaling.common.config;

import io.netty.channel.ChannelOption;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.endpoint.AbstractOAuth2AuthorizationGrantRequest;
import org.springframework.security.oauth2.client.endpoint.DefaultOAuth2TokenRequestHeadersConverter;
import org.springframework.security.oauth2.client.endpoint.DefaultOAuth2TokenRequestParametersConverter;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.web.reactive.function.OAuth2BodyExtractors;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;
import java.time.Instant;

@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "fint.client")
public class OAuthConfiguration {

    // Network timeout period must be lower than NAM connection cutoff (currently 60 seconds)
    private static final Duration NETWORK_TIMEOUT = Duration.ofSeconds(55);
    private static final AuthorizationGrantType PASSWORD_GRANT = new AuthorizationGrantType("password");
    private static final Duration TOKEN_CLOCK_SKEW = Duration.ofSeconds(60);
    private final WebClient tokenClient = WebClient.create();
    private final DefaultOAuth2TokenRequestHeadersConverter<PasswordGrantRequest> tokenHeaders =
            new DefaultOAuth2TokenRequestHeadersConverter<>();
    private final DefaultOAuth2TokenRequestParametersConverter<PasswordGrantRequest> tokenParameters =
            new DefaultOAuth2TokenRequestParametersConverter<>();

    private String baseUrl;
    private String username;
    private String password;
    private String registrationId;
    private String enabled;
    private Duration connectTimeout = Duration.ofSeconds(10);
    private Duration responseTimeout = NETWORK_TIMEOUT;
    private Duration pendingAcquireTimeout = Duration.ofSeconds(15);
    private Duration maxIdleTime = Duration.ofSeconds(20);
    private int maxConnections = 100;
    private int pendingAcquireMaxCount = 200;

    @Bean
    @ConditionalOnProperty(value = "fint.client.enabled", havingValue = "true", matchIfMissing = true)
    public ReactiveOAuth2AuthorizedClientManager authorizedClientManager(
            ReactiveClientRegistrationRepository clientRegistrationRepository,
            ReactiveOAuth2AuthorizedClientService authorizedClientService) {

        AuthorizedClientServiceReactiveOAuth2AuthorizedClientManager authorizedClientManager = new AuthorizedClientServiceReactiveOAuth2AuthorizedClientManager(
                clientRegistrationRepository,
                authorizedClientService
        );

        if (StringUtils.isEmpty(username)) throw new IllegalArgumentException("Username cannot be empty!");
        if (StringUtils.isEmpty(password)) throw new IllegalArgumentException("Password cannot be empty!");

        // NAM still uses the password grant, which Spring Security 7 no longer provides.
        authorizedClientManager.setAuthorizedClientProvider(ReactiveOAuth2AuthorizedClientProviderBuilder.builder()
                .refreshToken()
                .provider(this::authorizeWithPassword)
                .build());

        return authorizedClientManager;
    }

    private Mono<OAuth2AuthorizedClient> authorizeWithPassword(OAuth2AuthorizationContext context) {
        ClientRegistration registration = context.getClientRegistration();
        if (!PASSWORD_GRANT.equals(registration.getAuthorizationGrantType())) {
            return Mono.empty();
        }

        OAuth2AuthorizedClient current = context.getAuthorizedClient();
        if (current != null && (current.getRefreshToken() != null ||
                !Instant.now().isAfter(current.getAccessToken().getExpiresAt().minus(TOKEN_CLOCK_SKEW)))) {
            return Mono.empty();
        }

        return requestPasswordToken(registration)
                .onErrorMap(OAuth2AuthorizationException.class, exception ->
                        new ClientAuthorizationException(exception.getError(), registration.getRegistrationId(), exception))
                .map(response -> new OAuth2AuthorizedClient(registration, context.getPrincipal().getName(),
                        response.getAccessToken(), response.getRefreshToken()));
    }

    private Mono<OAuth2AccessTokenResponse> requestPasswordToken(ClientRegistration registration) {
        var request = new PasswordGrantRequest(registration);
        var parameters = tokenParameters.convert(request);
        parameters.set("username", username);
        parameters.set("password", password);
        if (!registration.getScopes().isEmpty()) {
            parameters.set(OAuth2ParameterNames.SCOPE, String.join(" ", registration.getScopes()));
        }

        return tokenClient.post()
                .uri(registration.getProviderDetails().getTokenUri())
                .headers(headers -> headers.addAll(tokenHeaders.convert(request)))
                .body(BodyInserters.fromFormData(parameters))
                .exchangeToMono(response -> response.body(OAuth2BodyExtractors.oauth2AccessTokenResponse()));
    }

    private static final class PasswordGrantRequest extends AbstractOAuth2AuthorizationGrantRequest {
        private PasswordGrantRequest(ClientRegistration registration) {
            super(PASSWORD_GRANT, registration);
        }
    }

    @Bean
    public ClientHttpConnector clientHttpConnector() {
        return new ReactorClientHttpConnector(HttpClient.create(
                        ConnectionProvider
                                .builder("laidback")
                                .maxConnections(maxConnections)
                                .pendingAcquireMaxCount(pendingAcquireMaxCount)
                                .pendingAcquireTimeout(pendingAcquireTimeout)
                                .metrics(true)
                                .maxLifeTime(Duration.ofMinutes(30))
                                .maxIdleTime(maxIdleTime)
                                .evictInBackground(Duration.ofSeconds(15))
                                .build())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(connectTimeout.toMillis()))
                .responseTimeout(responseTimeout)
        );
    }

    @Bean
    @ConditionalOnProperty(value = "fint.client.enabled", havingValue = "true", matchIfMissing = true)
    public WebClient webClient(
            WebClient.Builder builder,
            ReactiveOAuth2AuthorizedClientManager authorizedClientManager,
            ClientHttpConnector clientHttpConnector) {

        ServerOAuth2AuthorizedClientExchangeFilterFunction oauth2Client = new ServerOAuth2AuthorizedClientExchangeFilterFunction(authorizedClientManager);
        oauth2Client.setDefaultClientRegistrationId(registrationId);

        return builder
                .clientConnector(clientHttpConnector)
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(-1))
                .filter(oauth2Client)
                .baseUrl(baseUrl)
                .build();
    }

    @Bean
    @ConditionalOnProperty(value = "fint.client.enabled", havingValue = "false")
    public WebClient webClientWithoutOauth(
            WebClient.Builder builder,
            ClientHttpConnector clientHttpConnector) {

        return builder
                .clientConnector(clientHttpConnector)
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(-1))
                .baseUrl(baseUrl)
                .build();
    }
}
