package no.fint.betaling.integration

import no.fint.betaling.common.config.OAuthConfiguration
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.springframework.security.oauth2.client.InMemoryReactiveOAuth2AuthorizedClientService
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.InMemoryReactiveClientRegistrationRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.TimeUnit

class OAuthConfigurationSpec extends Specification {

    def 'FINT password grant sends the configured credentials and reuses a valid token'() {
        given:
        def server = new MockWebServer()
        server.enqueue(tokenResponse('initial', 3600))
        def manager = authorizedClientManager(server)
        def request = OAuth2AuthorizeRequest.withClientRegistrationId('fint').principal('service').build()

        when:
        def first = manager.authorize(request).block(Duration.ofSeconds(5))
        def second = manager.authorize(request).block(Duration.ofSeconds(5))
        def tokenRequest = server.takeRequest(5, TimeUnit.SECONDS)

        then:
        first.accessToken.tokenValue == 'initial'
        second.accessToken.tokenValue == 'initial'
        server.requestCount == 1
        tokenRequest.path == '/token?resourceServer=fint-api'
        tokenRequest.getHeader('Authorization') == 'Basic Y2xpZW50OnNlY3JldA=='
        tokenRequest.body.readUtf8().split('&').toSet() ==
                ['grant_type=password', 'username=service%2Buser', 'password=a%26b', 'scope=fint-client'] as Set

        cleanup:
        server.shutdown()
    }

    def 'FINT refreshes an expiring token when the server provides a refresh token'() {
        given:
        def server = new MockWebServer()
        server.enqueue(tokenResponse('initial', 1))
        server.enqueue(tokenResponse('refreshed', 3600))
        def manager = authorizedClientManager(server)
        def request = OAuth2AuthorizeRequest.withClientRegistrationId('fint').principal('service').build()

        when:
        def first = manager.authorize(request).block(Duration.ofSeconds(5))
        def second = manager.authorize(request).block(Duration.ofSeconds(5))
        server.takeRequest(5, TimeUnit.SECONDS)
        def refreshRequest = server.takeRequest(5, TimeUnit.SECONDS)

        then:
        first.accessToken.tokenValue == 'initial'
        second.accessToken.tokenValue == 'refreshed'
        refreshRequest.body.readUtf8().split('&').toSet() ==
                ['grant_type=refresh_token', 'refresh_token=refresh'] as Set

        cleanup:
        server.shutdown()
    }

    private static authorizedClientManager(MockWebServer server) {
        def registration = ClientRegistration.withRegistrationId('fint')
                .clientId('client')
                .clientSecret('secret')
                .authorizationGrantType(new AuthorizationGrantType('password'))
                .tokenUri(server.url('/token?resourceServer=fint-api').toString())
                .scope('fint-client')
                .build()
        def registrations = new InMemoryReactiveClientRegistrationRepository(registration)
        def configuration = new OAuthConfiguration(username: 'service+user', password: 'a&b')
        configuration.authorizedClientManager(registrations,
                new InMemoryReactiveOAuth2AuthorizedClientService(registrations))
    }

    private static MockResponse tokenResponse(String token, long expiresIn) {
        new MockResponse().setHeader('Content-Type', 'application/json')
                .setBody("""{"access_token":"${token}","token_type":"Bearer","expires_in":${expiresIn},"refresh_token":"refresh"}""")
    }
}
