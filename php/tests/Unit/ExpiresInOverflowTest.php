<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit;

use GuzzleHttp\Client;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Psr7\HttpFactory;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\AuthClient;
use Xzawed\Keycloak\ClientCredentialsTokenProvider;
use Xzawed\Keycloak\Jwks\JwksStore;
use Xzawed\Keycloak\JwtValidator;
use Xzawed\Keycloak\KeycloakConfig;
use Xzawed\Keycloak\OidcEndpoints;

/**
 * 터무니없는 `expires_in` — auth 레인은 league 의 덧셈이 float 로 넘친 값을 int 로 감아 「이미 만료」로 돌려줬고, 토큰 공급자는
 * 원시 `\TypeError` 를 던졌다. 둘 다 먼 미래(`PHP_INT_MAX`)로 포화한다.
 */
final class ExpiresInOverflowTest extends TestCase
{
    /** @return array<string, array{string}> */
    public static function values(): array
    {
        return ['int max' => [(string) PHP_INT_MAX], 'past int max' => ['99999999999999999999'], '1e400' => ['1e400']];
    }

    #[DataProvider('values')]
    public function testExpiresInOverflowSaturates(string $expiresIn): void
    {
        $body = '{"access_token":"t","token_type":"Bearer","expires_in":' . $expiresIn . '}';
        $answers = array_map(static fn (): Response => new Response(200, ['Content-Type' => 'application/json'], $body), range(1, 3));
        $http = new Client(['handler' => HandlerStack::create(new MockHandler($answers))]);
        $cfg = new KeycloakConfig(serverUrl: 'http://kc:8080', realm: 'r', clientId: 'c', clientSecret: 's');
        $endpoints = new OidcEndpoints($cfg);
        $factory = new HttpFactory();
        $validator = new JwtValidator($cfg, $endpoints, new JwksStore($endpoints->jwks(), $http, $factory));

        $auth = new AuthClient($cfg, $endpoints, $validator, $http);
        foreach ([$auth->clientCredentialsToken(), $auth->refresh('rt')] as $set) {
            self::assertSame(PHP_INT_MAX, $set->expiresAt);
            self::assertFalse($set->isExpired());
            self::assertGreaterThan(0, $set->expiresIn);
        }

        $provider = new ClientCredentialsTokenProvider($cfg, $endpoints, $http, $factory, $factory);
        self::assertSame('t', $provider->getToken());
        self::assertSame('t', $provider->getToken()); // 캐시 — 답은 셋뿐이라 다시 부여하면 실패한다
    }
}
