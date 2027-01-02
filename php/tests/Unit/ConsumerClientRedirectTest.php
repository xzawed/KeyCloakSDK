<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit;

use GuzzleHttp\Client as GuzzleClient;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Psr7\HttpFactory;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\AuthClient;
use Xzawed\Keycloak\ClientCredentialsTokenProvider;
use Xzawed\Keycloak\Exception\KeycloakException;
use Xzawed\Keycloak\Jwks\JwksStore;
use Xzawed\Keycloak\JwtValidator;
use Xzawed\Keycloak\KeycloakConfig;
use Xzawed\Keycloak\OidcEndpoints;

/**
 * 소비자가 넘긴 Guzzle 클라이언트 — 그것이 리다이렉트를 따르게 지어졌어도 SDK 의 요청은 따르지 않는다
 * (등록부 consumer-http-client-redirect-enforce). `AuthClient` 는 요청마다 `allow_redirects` 를 끄고, PSR-18 로 부르는 둘
 * (`ClientCredentialsTokenProvider` · `JwksStore`)은 Guzzle 의 `sendRequest()` 가 끈다.
 *
 * 큐는 [리다이렉트, 200] 이다 — 따라가면 200 이 소비되고, 따라가지 않으면 남는다.
 */
final class ConsumerClientRedirectTest extends TestCase
{
    private const LOCATION = 'https://other.invalid/landing';

    /** 200 이면 어느 기능에서든 쓸 수 있는 답 — 3xx 에 실려도 답이 아니다. */
    private const ANSWER = '{"access_token":"AT","token_type":"Bearer","expires_in":300,"active":true,"keys":[{"kty":"RSA","kid":"k","n":"AQAB","e":"AQAB"}]}';
    private const JSON = ['Content-Type' => 'application/json'];

    /** @return iterable<string, array{string, int, array<string, mixed>}> */
    public static function cells(): iterable
    {
        $clients = ['default' => [], 'explicitly on' => ['allow_redirects' => ['max' => 5, 'strict' => true]]];
        foreach (['client_credentials', 'refresh', 'code', 'introspect', 'logout', 'provider', 'jwks'] as $lane) {
            foreach ([301, 302, 303, 307, 308] as $status) {
                foreach ($clients as $name => $options) {
                    yield "{$lane} {$status} {$name}" => [$lane, $status, $options];
                }
            }
        }
    }

    /** @param array<string, mixed> $options */
    #[DataProvider('cells')]
    public function testARedirectIsNeverFollowed(string $lane, int $status, array $options): void
    {
        [$mock, $client] = self::redirecting($status, $options);

        $refused = null;
        try {
            self::call($lane, $client);
        } catch (KeycloakException $e) {
            $refused = $e;
        }

        self::assertCount(1, $mock, 'the answer at the new location must stay unread');
        self::assertNotNull($refused, 'a redirect is not an answer');
        self::assertSame('kc.invalid', $mock->getLastRequest()?->getUri()->getHost());
    }

    /** 대조군 — 같은 큐와 같은 클라이언트가 SDK 밖에서는 따라간다. 이것이 없으면 위 시험은 탐침이 눈먼 것과 구별되지 않는다. */
    public function testTheSameClientFollowsOutsideTheSdk(): void
    {
        foreach ([301, 302, 303, 307, 308] as $status) {
            [$mock, $client] = self::redirecting($status, []);
            $client->request('POST', 'https://kc.invalid/x', ['form_params' => ['a' => 'b']]);
            self::assertCount(0, $mock, "HTTP {$status}");
            self::assertSame('other.invalid', $mock->getLastRequest()?->getUri()->getHost());
        }
    }

    /**
     * @param array<string, mixed> $options
     *
     * @return array{MockHandler, GuzzleClient}
     */
    private static function redirecting(int $status, array $options): array
    {
        $mock = new MockHandler([
            new Response($status, ['Location' => self::LOCATION] + self::JSON, self::ANSWER),
            new Response(200, self::JSON, self::ANSWER),
        ]);

        return [$mock, new GuzzleClient(['handler' => HandlerStack::create($mock)] + $options)];
    }

    private static function call(string $lane, GuzzleClient $http): void
    {
        $config = new KeycloakConfig(serverUrl: 'https://kc.invalid', realm: 'r', clientId: 'c', clientSecret: 'fake-secret', redirectUri: 'https://app.invalid/cb');
        $endpoints = new OidcEndpoints($config);
        $factory = new HttpFactory();
        $jwks = new JwksStore($endpoints->jwks(), $http, $factory);
        $auth = new AuthClient($config, $endpoints, new JwtValidator($config, $endpoints, $jwks), $http);
        match ($lane) {
            'client_credentials' => $auth->clientCredentialsToken(),
            'refresh' => $auth->refresh('fake-refresh'),
            'code' => $auth->exchangeCode('fake-code', str_repeat('v', 43)),
            'introspect' => $auth->introspect('fake-token'),
            'logout' => $auth->logout('fake-refresh'),
            'provider' => (new ClientCredentialsTokenProvider($config, $endpoints, $http, $factory, $factory))->getToken(),
            'jwks' => $jwks->getKeyByKid('k'),
            default => self::fail("unknown lane {$lane}"),
        };
    }
}
