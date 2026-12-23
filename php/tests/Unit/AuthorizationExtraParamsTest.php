<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit;

use GuzzleHttp\Client;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Psr7\HttpFactory;
use League\OAuth2\Client\Provider\AbstractProvider;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Psr\Http\Client\ClientInterface;
use Psr\Http\Message\RequestInterface;
use Psr\Http\Message\ResponseInterface;
use Xzawed\Keycloak\AuthClient;
use Xzawed\Keycloak\Exception\KeycloakConfigError;
use Xzawed\Keycloak\Internal\PkceKeycloakProvider;
use Xzawed\Keycloak\Jwks\JwksStore;
use Xzawed\Keycloak\JwtValidator;
use Xzawed\Keycloak\KeycloakConfig;
use Xzawed\Keycloak\OidcEndpoints;
use Xzawed\Keycloak\Token\AuthorizationRequest;

/**
 * 인가 URL 에 호출자가 더하는 매개변수(`$extraParams`) — 규칙 · 순서 · 문구는 아홉 언어가 같다(`Internal\ExtraAuthorizationParams`).
 * HTTP 를 부르면 던지는 전송 위에서 돌린다 — URL 을 만드는 데 요청은 없다.
 */
final class AuthorizationExtraParamsTest extends TestCase
{
    private const REDIRECT_URI = 'https://app/cb';
    private const BAD_NAME = 'invalid extra authorization parameter name';
    /** 오늘의 URL 이 싣는 이름 전부 — `approval_prompt` 는 league 가 스스로 더한다. */
    private const TODAY = [
        'approval_prompt', 'client_id', 'code_challenge', 'code_challenge_method', 'nonce', 'redirect_uri', 'response_type', 'scope', 'state',
    ];

    /** @return iterable<string, array{string, string}> */
    public static function accepted(): iterable
    {
        yield 'login_hint' => ['login_hint', '김 철수+a@ex.com'];
        yield 'prompt' => ['prompt', 'login'];
        yield 'kc_idp_hint' => ['kc_idp_hint', 'google'];
        yield 'max_age 0' => ['max_age', '0'];
        yield 'max_age abc' => ['max_age', 'abc'];
        yield 'claims' => ['claims', '{"id_token":{"acr":null}}'];
        yield 'ui_locales' => ['ui_locales', 'ko en'];
        yield 'empty value' => ['acr_values', ''];
        yield 'value with query syntax' => ['login_hint', '&state=x#f%41'];
        yield 'four-byte character' => ['login_hint', "\xF0\x9F\x98\x80"];
        yield 'every name character class' => ['X.y_z~0-9', 'v'];
        yield 'numeric name (an int key)' => ['5', 'v'];
    }

    #[DataProvider('accepted')]
    public function testAnExtraArrivesWithTheExactValueBesideTheSdksOwn(string $name, string $value): void
    {
        $request = self::auth()->createAuthorizationRequest(self::REDIRECT_URI, [$name => $value]);
        $query = self::query($request->url);
        self::assertSame([$value], $query[$name] ?? null);
        self::assertSdkParametersOnce($query, $request);
        self::assertCount(\count(self::TODAY) + 1, $query);
    }

    public function testSeveralExtrasAllArrive(): void
    {
        $extras = [];
        foreach (self::accepted() as [$name, $value]) {
            $extras[$name] = $value;
        }
        $request = self::auth()->createAuthorizationRequest(null, $extras);
        $query = self::query($request->url);
        foreach ($extras as $name => $value) {
            self::assertSame([$value], $query[$name] ?? null, "extra {$name}");
        }
        self::assertSdkParametersOnce($query, $request);
        self::assertCount(\count(self::TODAY) + \count($extras), $query);
    }

    public function testWithoutExtrasTheUrlHasExactlyTodaysParameters(): void
    {
        foreach ([self::auth()->createAuthorizationRequest(), self::auth()->createAuthorizationRequest(self::REDIRECT_URI, [])] as $request) {
            $query = self::query($request->url);
            $names = array_keys($query);
            sort($names);
            self::assertSame(self::TODAY, $names);
            self::assertSame(['auto'], $query['approval_prompt']);
            self::assertSdkParametersOnce($query, $request);
        }
    }

    /** league 는 `approval_prompt=auto` 를 스스로 더한다 — 호출자가 어떤 대소문자로 주든 그 하나만 실린다. */
    public function testACallersApprovalPromptReplacesTheLibrarysInAnyCase(): void
    {
        foreach (['approval_prompt', 'Approval_Prompt', 'APPROVAL_PROMPT'] as $name) {
            $request = self::auth()->createAuthorizationRequest(null, [$name => 'force']);
            $query = self::query($request->url);
            self::assertSame(['force'], $query[$name] ?? null);
            self::assertCount(\count(self::TODAY), $query);
            self::assertSdkParametersOnce($query, $request);
        }
        // 한 호출이 고른 이름은 다음 호출에 남지 않는다.
        $auth = self::auth();
        $auth->createAuthorizationRequest(null, ['Approval_Prompt' => 'force']);
        self::assertSame(['auto'], self::query($auth->createAuthorizationRequest()->url)['approval_prompt'] ?? null);
    }

    /** @return iterable<string, array{string}> */
    public static function reserved(): iterable
    {
        $names = [
            'response_type', 'client_id', 'redirect_uri', 'scope', 'state', 'nonce', 'code_challenge', 'code_challenge_method',
            'request', 'request_uri', 'response_mode', 'client_secret', 'client_assertion', 'client_assertion_type', 'code_verifier',
            'Client_Id', 'STATE', 'Redirect_Uri', 'CLIENT_ID',
        ];
        foreach ($names as $name) {
            yield $name => [$name];
        }
    }

    #[DataProvider('reserved')]
    public function testAReservedNameIsRefusedInAnyCase(string $name): void
    {
        self::assertSame('extra authorization parameter not allowed: ' . $name, self::refusal([$name => 'v']));
    }

    /** PHP 8.2 부터 `strtolower` 는 로캘을 타지 않는다 — 터키어 로캘이 깔린 자리에서 그것을 잰다(없으면 setlocale 이 false 다). */
    public function testAReservedNameIsRefusedUnderATurkishLocale(): void
    {
        $before = setlocale(LC_CTYPE, '0');
        $turkish = setlocale(LC_CTYPE, 'tr_TR.ISO8859-9', 'tr_TR.ISO-8859-9', 'tr_TR', 'tr_TR.UTF-8', 'tr-TR', 'Turkish_Turkey.1254');
        try {
            if ($turkish === false) {
                self::markTestSkipped('no Turkish locale on this machine');
            }
            foreach (self::reserved() as [$name]) {
                $upper = strtoupper($name);
                self::assertSame('extra authorization parameter not allowed: ' . $upper, self::refusal([$upper => 'v']));
            }
        } finally {
            if (\is_string($before)) {
                setlocale(LC_CTYPE, $before);
            }
        }
    }

    /** @return iterable<string, array{string}> */
    public static function badNames(): iterable
    {
        yield 'empty' => [''];
        yield 'space' => ['a b'];
        yield '=' => ['a=b'];
        yield '&' => ['a&b'];
        yield 'U+017F' => ["\xC5\xBFtate"];
        yield 'state + newline' => ["state\n"];
        yield 'login_hint + newline' => ["login_hint\n"];
        yield 'percent' => ['login_hint%00'];
        yield 'non-ASCII' => ["\xC3\xA9"];
        yield 'invalid UTF-8' => ["a\xFF"];
    }

    #[DataProvider('badNames')]
    public function testAMalformedNameIsRefusedWithoutQuotingIt(string $name): void
    {
        self::assertSame(self::BAD_NAME, self::refusal([$name => 'v']));
    }

    public function testANameGivenTwiceIgnoringCaseIsRefused(): void
    {
        self::assertSame('duplicate extra authorization parameter: PROMPT', self::refusal(['prompt' => 'login', 'PROMPT' => 'none']));
        self::assertSame('duplicate extra authorization parameter: prompt', self::refusal(['Prompt' => 'login', 'prompt' => 'login']));
    }

    /** @return iterable<string, array{mixed}> */
    public static function badValues(): iterable
    {
        yield 'null' => [null];
        yield 'int' => [0];
        yield 'bool' => [true];
        yield 'float' => [1.5];
        yield 'array' => [['a']];
        yield 'object' => [new \ArrayObject()];
        yield 'invalid UTF-8' => ["a\xFF"];
        yield 'truncated UTF-8' => ["a\xEA\xB9"];
        yield 'surrogate bytes' => ["\xED\xA0\x80"];
        yield 'overlong' => ["\xC0\xAF"];
    }

    #[DataProvider('badValues')]
    public function testABadValueIsRefused(mixed $value): void
    {
        self::assertSame('invalid value for extra authorization parameter: Login_Hint', self::refusal(['Login_Hint' => $value]));
    }

    /** 값은 메시지 · 문자열 꼴 · 원인 · SDK 프레임의 트레이스 인자(`zend.exception_ignore_args=0`) 어디에도 없다. */
    public function testARefusalQuotesNoValue(): void
    {
        $ignoreArgs = ini_set('zend.exception_ignore_args', '0');
        try {
            foreach (['Login_Hint' => "CANARY\xFF", 'state' => 'CANARY', 'a b' => 'CANARY'] as $name => $value) {
                try {
                    self::auth()->createAuthorizationRequest(self::REDIRECT_URI, ['id_token_hint' => 'CANARY', $name => $value]);
                    self::fail("{$name} was not refused");
                } catch (KeycloakConfigError $e) {
                    self::assertNull($e->getPrevious());
                    self::assertStringNotContainsString('CANARY', (string) $e);
                    $args = [];
                    foreach ($e->getTrace() as $frame) {
                        if (\in_array($frame['function'], ['check', 'createAuthorizationRequest'], true)) {
                            $args[] = print_r($frame['args'] ?? [], true);
                        }
                    }
                    self::assertCount(2, $args);
                    self::assertStringContainsString(self::REDIRECT_URI, implode($args));   // 전제: 인자가 실제로 모였다
                    self::assertStringNotContainsString('CANARY', implode($args));
                }
            }
        } finally {
            if ($ignoreArgs !== false) {
                ini_set('zend.exception_ignore_args', $ignoreArgs);
            }
        }
    }

    /** 항목은 준 순서대로, 항목 안에서는 이름 → 예약 → 중복 → 값. */
    public function testTheFirstOffendingEntryAndRuleWin(): void
    {
        self::assertSame('extra authorization parameter not allowed: state', self::refusal(['state' => null, 'a b' => 'v']));
        self::assertSame(self::BAD_NAME, self::refusal(['a b' => null, 'state' => 'v']));
        self::assertSame('duplicate extra authorization parameter: PROMPT', self::refusal(['prompt' => 'login', 'PROMPT' => null]));
        self::assertSame('invalid value for extra authorization parameter: prompt', self::refusal(['prompt' => null, 'PROMPT' => 'v']));
    }

    public function testTheRedirectUriIsJudgedFirstAndNothingIsGeneratedOnARefusal(): void
    {
        $auth = self::auth();
        self::assertSame(
            'invalid redirect_uri: a fragment is not allowed (RFC 6749 §3.1.2)',
            self::refusal(['state' => 'v'], $auth, 'https://app/cb#f'),
        );
        self::assertSame('extra authorization parameter not allowed: state', self::refusal(['state' => 'v'], $auth));
        $provider = (new \ReflectionProperty(AuthClient::class, 'provider'))->getValue($auth);
        self::assertInstanceOf(PkceKeycloakProvider::class, $provider);
        foreach (['state', 'pkceCode'] as $field) {
            self::assertNull((new \ReflectionProperty(AbstractProvider::class, $field))->getValue($provider), $field);
        }
    }

    /**
     * 리플렉션으로 부른다 — 선언한 `array<string>` 밖의 값(null · int …)을 일부러 넘긴다.
     *
     * @param array<mixed> $extras
     */
    private static function refusal(array $extras, ?AuthClient $auth = null, string $redirectUri = self::REDIRECT_URI): ?string
    {
        try {
            (new \ReflectionMethod(AuthClient::class, 'createAuthorizationRequest'))->invoke($auth ?? self::auth(), $redirectUri, $extras);
        } catch (KeycloakConfigError $e) {
            self::assertNull($e->getPrevious());

            return $e->getMessage();
        }

        return null;
    }

    /** @param array<list<string>> $query */
    private static function assertSdkParametersOnce(array $query, AuthorizationRequest $request): void
    {
        self::assertSame(['code'], $query['response_type'] ?? null);
        self::assertSame(['app'], $query['client_id'] ?? null);
        self::assertSame([self::REDIRECT_URI], $query['redirect_uri'] ?? null);
        self::assertSame(['openid'], $query['scope'] ?? null);
        self::assertSame([$request->state], $query['state'] ?? null);
        self::assertSame([$request->nonce], $query['nonce'] ?? null);
        self::assertSame([rtrim(strtr(base64_encode(hash('sha256', $request->codeVerifier, true)), '+/', '-_'), '=')], $query['code_challenge'] ?? null);
        self::assertSame(['S256'], $query['code_challenge_method'] ?? null);
        $folded = array_map(static fn (int|string $name): string => strtolower((string) $name), array_keys($query));
        self::assertSame($folded, array_values(array_unique($folded)), 'two names equal ignoring case');
    }

    /**
     * 이름마다 값 전부(디코드) — `parse_str` 은 같은 키가 둘이면 뒤만 남기고 이름의 `.` 을 `_` 로 바꾼다.
     *
     * @return array<list<string>>
     */
    private static function query(string $url): array
    {
        $query = parse_url($url, PHP_URL_QUERY);
        self::assertIsString($query);
        $out = [];
        foreach (explode('&', $query) as $pair) {
            self::assertStringContainsString('=', $pair);
            [$name, $value] = explode('=', $pair, 2) + [1 => ''];
            $out[rawurldecode($name)][] = rawurldecode($value);
        }

        return $out;
    }

    private static function auth(): AuthClient
    {
        $cfg = new KeycloakConfig(
            serverUrl: 'https://kc.example.com',
            realm: 'r',
            clientId: 'app',
            clientSecret: 's',
            redirectUri: self::REDIRECT_URI,
        );
        $endpoints = new OidcEndpoints($cfg);
        $noHttp = static function (RequestInterface $request): never {
            throw new \LogicException('the authorization URL needs no request');
        };
        $jwksHttp = new class () implements ClientInterface {
            public function sendRequest(RequestInterface $r): ResponseInterface
            {
                throw new \LogicException('JWKS must not be fetched here');
            }
        };
        $validator = new JwtValidator($cfg, $endpoints, new JwksStore($endpoints->jwks(), $jwksHttp, new HttpFactory()));

        return new AuthClient($cfg, $endpoints, $validator, new Client(['handler' => HandlerStack::create($noHttp)]));
    }
}
