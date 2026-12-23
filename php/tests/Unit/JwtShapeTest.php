<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit;

use GuzzleHttp\Psr7\HttpFactory;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Psr\Http\Client\ClientInterface;
use Psr\Http\Message\RequestInterface;
use Psr\Http\Message\ResponseInterface;
use Xzawed\Keycloak\Exception\TokenValidationError;
use Xzawed\Keycloak\Jwks\JwksStore;
use Xzawed\Keycloak\JwtValidator;
use Xzawed\Keycloak\KeycloakConfig;
use Xzawed\Keycloak\OidcEndpoints;

/**
 * realm 키로 **제대로 서명된** 토큰의 모양 검사(등록부 `jwt-signed-token-divergences`) — `crit` 가 있는 머리(RFC 7515 §4.1.11)와
 * 유한한 JSON 수가 아닌 `exp`. 전에는 `crit` 를 보지 않았고, `1e400` 은 만료되지 않는 토큰이 됐고, 문자열 `exp` 도 받았다.
 */
final class JwtShapeTest extends TestCase
{
    private const HEADER = '{"alg":"RS256","typ":"JWT","kid":"k1"%s}';

    /** @return iterable<string, array{string}> */
    public static function critValues(): iterable
    {
        foreach (['["exp"]', '["x\r\nforged"]', '["b64"]', '["b64"],"b64":true', '[]', '"exp"', 'null'] as $crit) {
            yield $crit => [$crit];
        }
    }

    #[DataProvider('critValues')]
    public function testCritHeaderRefusedBeforeAnyJwksRequest(string $crit): void
    {
        $http = self::jwks();
        $header = sprintf(self::HEADER, ',"crit":' . $crit);
        foreach (['Bearer', 'ID'] as $typ) {
            self::assertSame('critical header parameters are not supported', self::refusal($http, $header, (string) (time() + 300), $typ));
        }
        self::assertSame(0, $http->requests);
    }

    /** @return iterable<string, array{string}> */
    public static function badExp(): iterable
    {
        foreach (['1e400', '-1e400', '"9999999999"', '"soon"', '1' . str_repeat('0', 400), 'true', '[9999999999]', '{"a":1}'] as $exp) {
            yield substr($exp, 0, 12) => [$exp];
        }
    }

    #[DataProvider('badExp')]
    public function testExpMustBeAFiniteNumber(string $exp): void
    {
        foreach (['Bearer', 'ID'] as $typ) {
            self::assertNotNull(self::refusal(self::jwks(), sprintf(self::HEADER, ''), $exp, $typ));
        }
    }

    public function testIssArrayAndNonObjectPayloadsAreRefused(): void
    {
        $header = sprintf(self::HEADER, '');
        foreach ([sprintf('{"iss":["https://kc:8080/realms/it-realm"],"aud":"it-client","typ":"Bearer","exp":%d}', time() + 300), '7', '"text"', 'null', '[]'] as $payload) {
            self::assertNotNull(self::refusalOf(self::jwks(), $header, $payload, 'Bearer'), $payload);
        }
    }

    public function testControlNumericExpIsAccepted(): void
    {
        $future = time() + 300;
        foreach ([(string) $future, $future . '.5'] as $exp) {
            self::assertNull(self::refusal(self::jwks(), sprintf(self::HEADER, ''), $exp, 'Bearer'));
            self::assertNull(self::refusal(self::jwks(), sprintf(self::HEADER, ''), $exp, 'ID'));
        }
    }

    /** The refusal's message, or null when the token was accepted. */
    private static function refusal(ClientInterface $http, string $header, string $exp, string $typ): ?string
    {
        return self::refusalOf($http, $header, sprintf('{"iss":"https://kc:8080/realms/it-realm","aud":"it-client","azp":"it-client","sub":"s1","typ":"%s","exp":%s}', $typ, $exp), $typ);
    }

    private static function refusalOf(ClientInterface $http, string $header, string $payload, string $typ): ?string
    {
        $cfg = new KeycloakConfig(serverUrl: 'https://kc:8080', realm: 'it-realm', clientId: 'it-client');
        $v = new JwtValidator($cfg, new OidcEndpoints($cfg), new JwksStore('https://kc:8080/certs', $http, new HttpFactory()));
        $input = self::b64($header) . '.' . self::b64($payload);
        self::assertTrue(openssl_sign($input, $signature, self::key(), OPENSSL_ALGO_SHA256));
        self::assertIsString($signature);
        $jwt = $input . '.' . self::b64($signature);
        try {
            $typ === 'ID' ? $v->validateIdToken($jwt, 'it-client') : $v->validate($jwt);

            return null;
        } catch (TokenValidationError $e) {
            return $e->getMessage();
        }
    }

    private static function b64(string $s): string
    {
        return rtrim(strtr(base64_encode($s), '+/', '-_'), '=');
    }

    private static function key(): \OpenSSLAsymmetricKey
    {
        static $key = null;
        $key ??= openssl_pkey_new(['private_key_bits' => 2048, 'private_key_type' => OPENSSL_KEYTYPE_RSA]);
        self::assertInstanceOf(\OpenSSLAsymmetricKey::class, $key);

        return $key;
    }

    /** @return ClientInterface&object{requests: int} */
    private static function jwks(): ClientInterface
    {
        $details = openssl_pkey_get_details(self::key());
        self::assertIsArray($details);
        $rsa = $details['rsa'];
        self::assertIsArray($rsa);
        self::assertIsString($rsa['n']);
        self::assertIsString($rsa['e']);
        $body = json_encode(['keys' => [['kty' => 'RSA', 'kid' => 'k1', 'use' => 'sig', 'alg' => 'RS256', 'n' => self::b64($rsa['n']), 'e' => self::b64($rsa['e'])]]], JSON_THROW_ON_ERROR);

        return new class ($body) implements ClientInterface {
            public int $requests = 0;

            public function __construct(private readonly string $body) {}

            public function sendRequest(RequestInterface $request): ResponseInterface
            {
                ++$this->requests;

                return new Response(200, [], $this->body);
            }
        };
    }
}
