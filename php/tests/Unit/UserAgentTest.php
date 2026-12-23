<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit;

use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Exception\KeycloakTransportError;
use Xzawed\Keycloak\Internal\UserAgent;
use Xzawed\Keycloak\KeycloakClient;
use Xzawed\Keycloak\KeycloakConfig;

/** SDK 가 만드는 두 Guzzle 클라이언트의 모든 요청(league · JWKS · fschmtt)이 같은 User-Agent 를 싣는다 — 전에는 `GuzzleHttp/7` 이었다. */
final class UserAgentTest extends TestCase
{
    public function testEveryLaneSendsTheSdkUserAgent(): void
    {
        $sock = stream_socket_server('tcp://127.0.0.1:0');
        self::assertNotFalse($sock);
        $address = (string) stream_socket_get_name($sock, false);
        fclose($sock);
        $log = (string) tempnam(sys_get_temp_dir(), 'ua-');
        $pipes = [];
        $proc = proc_open(
            [PHP_BINARY, '-S', $address, __DIR__ . '/Fixtures/user-agent-router.php'],
            [0 => ['pipe', 'r'], 1 => ['file', $log . '.out', 'a'], 2 => ['file', $log . '.out', 'a']],
            $pipes,
            null,
            ['UA_LOG' => $log] + getenv(),
        );
        self::assertIsResource($proc);
        try {
            for ($i = 0; $i < 500 && ($c = @stream_socket_client("tcp://$address", $en, $es, 0.2)) === false; $i++) {
                usleep(20_000);
            }
            $kc = KeycloakClient::create(new KeycloakConfig(serverUrl: "http://$address", realm: 'r', clientId: 'c', clientSecret: 's'));
            $kc->auth()->clientCredentialsToken();
            $kc->auth()->introspect('t');
            $kc->auth()->logout('rt');
            $b64 = static fn (string $s): string => rtrim(strtr(base64_encode($s), '+/', '-_'), '=');
            try {
                $kc->auth()->validate($b64('{"alg":"RS256","kid":"k1"}') . '.' . $b64('{"sub":"u"}') . '.c2ln');
                self::fail('서명한 키가 없는 토큰을 받았다');
            } catch (KeycloakTransportError) {
            }
            $kc->admin()->users()->get('u1');
            $lines = (array) file($log, FILE_IGNORE_NEW_LINES);
        } finally {
            proc_terminate($proc);
            proc_close($proc);
            @unlink($log);
            @unlink($log . '.out');
        }
        $lanes = array_map(static fn (mixed $l): string => explode(' ', (string) $l, 2)[0], $lines);
        self::assertSame([], array_diff(['token', 'introspect', 'logout', 'certs', 'u1'], $lanes));
        self::assertSame(2, array_count_values($lanes)['token'], 'auth 의 그랜트 · admin 의 그랜트');
        self::assertSame(array_map(static fn (string $l): string => $l . ' ' . UserAgent::value(), $lanes), $lines);
        self::assertStringStartsWith('keycloak-sdk-php', UserAgent::value());
    }

    #[DataProvider('versions')]
    public function testOnlyANumberedVersionIsSent(?string $installed, string $expected): void
    {
        self::assertSame($expected, UserAgent::of($installed));
    }

    /** @return array<string, array{?string, string}> */
    public static function versions(): array
    {
        return [
            'tag' => ['1.7.0', 'keycloak-sdk-php/1.7.0'],
            'v tag' => ['v1.7.0', 'keycloak-sdk-php/1.7.0'],
            'branch alias' => ['1.x-dev', 'keycloak-sdk-php/1.x-dev'],
            'branch' => ['dev-feature/x', 'keycloak-sdk-php'],
            'line break' => ["1.7.0\n", 'keycloak-sdk-php'],
            'not installed' => [null, 'keycloak-sdk-php'],
        ];
    }
}
