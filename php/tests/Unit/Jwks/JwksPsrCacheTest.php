<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit\Jwks;

use GuzzleHttp\Psr7\{HttpFactory, Response};
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Psr\Http\Client\ClientInterface;
use Psr\Http\Message\{RequestInterface, ResponseInterface};
use Psr\SimpleCache\CacheInterface;
use Xzawed\Keycloak\Exception\KeycloakTransportError;
use Xzawed\Keycloak\Exception\TokenValidationError;
use Xzawed\Keycloak\Jwks\JwksStore;
use Xzawed\Keycloak\{KeycloakClient, KeycloakConfig};

/**
 * PSR-16 JWKS 공유 훅(registry `php-no-psr-cache-hook`) — PHP-FPM 은 요청마다 새 프로세스라 `JwksStore` 의 메모리
 * 캐시가 요청을 넘지 못하고 첫 검증마다 JWKS 를 다시 받았다. 소비자가 주는 PSR-16 캐시에 **받은 그대로의 JWKS
 * 문서**를 두고, 다음 스토어는 그것을 네트워크와 **같은** 파싱·검증 경로로 읽는다.
 */
final class JwksPsrCacheTest extends TestCase
{
    private const URI = 'http://kc/realms/r/protocol/openid-connect/certs';

    private static function doc(string ...$kids): string
    {
        return json_encode(['keys' => array_map(static fn (string $k): array => ['kid' => $k, 'kty' => 'RSA', 'n' => 'x', 'e' => 'AQAB'], $kids)], JSON_THROW_ON_ERROR);
    }

    /** @param list<ResponseInterface> $responses 차례대로 돌려줄 응답 — 다 쓰면 시험이 실패한다 */
    private static function http(array $responses): CountingHttp
    {
        return new CountingHttp($responses);
    }

    private static function store(ClientInterface $http, ?CacheInterface $cache, int $minRefetch = 30): JwksStore
    {
        return new JwksStore(self::URI, $http, new HttpFactory(), $minRefetch, cache: $cache);
    }

    private static function key(): string
    {
        return self::cacheKeyOf(self::store(self::http([]), new ArrayCache()));
    }

    private static function cacheKeyOf(JwksStore $store): string
    {
        $m = new \ReflectionMethod($store, 'cacheKey');
        $k = $m->invoke($store);
        self::assertIsString($k);

        return $k;
    }

    public function testJwksPsrCacheHitServesASecondStoreWithoutAnyHttpRequest(): void
    {
        $cache = new ArrayCache();
        $body = self::doc('k1');
        $first = self::http([new Response(200, [], $body)]);
        self::assertSame('k1', self::store($first, $cache)->getKeyByKid('k1')['kid']);
        self::assertSame(1, $first->calls);
        // 받은 그대로의 문서가 그 키 아래 TTL 과 함께 들어갔다
        self::assertSame([self::key() => $body], $cache->data);
        self::assertSame([JwksStore::JWKS_CACHE_TTL_SECONDS], $cache->ttls);

        // 다음 FPM 요청 = 새 스토어 — 같은 캐시만 나눈다
        $second = self::http([]);
        self::assertSame('k1', self::store($second, $cache)->getKeyByKid('k1')['kid']);
        $third = self::http([]);
        self::assertSame('k1', self::store($third, $cache)->getKeyByKid('k1')['kid']);
        self::assertSame(0, $second->calls + $third->calls);
    }

    public function testJwksPsrCacheUnknownKidInTheCachedDocumentFetchesThenUpdatesTheCache(): void
    {
        $cache = new ArrayCache();
        $cache->data[self::key()] = self::doc('k1');
        $rotated = self::doc('k1', 'k2');
        $http = self::http([new Response(200, [], $rotated)]);

        self::assertSame('k2', self::store($http, $cache)->getKeyByKid('k2')['kid']);
        self::assertSame(1, $http->calls);
        self::assertSame($rotated, $cache->data[self::key()]);
    }

    public function testJwksPsrCacheRotationAnotherStoreAlreadyFetchedResolvesWithoutHttp(): void
    {
        $cache = new ArrayCache();
        $a = self::store($httpA = self::http([new Response(200, [], self::doc('k1'))]), $cache);
        self::assertSame('k1', $a->getKeyByKid('k1')['kid']);
        // 다른 워커가 회전 뒤의 문서를 받아 캐시에 썼다
        $cache->data[self::key()] = self::doc('k1', 'k2');

        self::assertSame('k2', $a->getKeyByKid('k2')['kid']);
        self::assertSame(1, $httpA->calls);
    }

    public function testJwksPsrCacheForgedKidFloodReadsTheCacheOncePerRefetchWindow(): void
    {
        $cache = new ArrayCache();
        $store = self::store($http = self::http([new Response(200, [], self::doc('k1')), new Response(200, [], self::doc('k1'))]), $cache, 60);
        $store->getKeyByKid('k1');
        $gets = $cache->gets;
        for ($i = 0; $i < 20; $i++) {
            try {
                $store->getKeyByKid('forged-' . $i);
                self::fail('a forged kid must be refused');
            } catch (TokenValidationError) {
            }
        }
        // 창 하나에 캐시 읽기 한 번 · 네트워크 한 번 — 위조 kid 가 캐시 백엔드도 IdP 도 두드리지 못한다
        self::assertSame(1, $cache->gets - $gets);
        self::assertSame(2, $http->calls);
    }

    public function testJwksPsrCacheGetAndSetThrowingStillValidateOverTheNetwork(): void
    {
        foreach ([new ThrowingCache(new CacheArgumentError('bad key')), new ThrowingCache(new \RuntimeException('redis down'))] as $cache) {
            $http = self::http([new Response(200, [], self::doc('k1'))]);
            self::assertSame('k1', self::store($http, $cache)->getKeyByKid('k1')['kid']);
            self::assertSame(1, $http->calls);
            self::assertSame(1, $cache->gets);
            self::assertSame(1, $cache->sets);
        }
    }

    /** @return array<string, array{mixed}> */
    public static function unusableValues(): array
    {
        return [
            'not a string' => [['keys' => [['kid' => 'k1', 'kty' => 'RSA']]]],
            'not json' => ['{"keys":'],
            'not a key set' => ['{"nokeys":[]}'],
            'empty key set' => ['{"keys":[]}'],
            'only a symmetric key' => ['{"keys":[{"kid":"k1","kty":"oct","k":"c2VjcmV0"}]}'],
            'no kid' => ['{"keys":[{"kty":"RSA"}]}'],
        ];
    }

    #[DataProvider('unusableValues')]
    public function testJwksPsrCacheUnusableCachedValueIsAMissAndIsOverwritten(mixed $value): void
    {
        $cache = new ArrayCache();
        $cache->data[self::key()] = $value;
        $body = self::doc('k1');
        $http = self::http([new Response(200, [], $body)]);

        $jwk = self::store($http, $cache)->getKeyByKid('k1');
        self::assertSame('RSA', $jwk['kty']);
        self::assertSame(1, $http->calls);
        self::assertSame($body, $cache->data[self::key()]);
    }

    public function testJwksPsrCacheOversizedCachedValueIsAMiss(): void
    {
        $cache = new ArrayCache();
        // 상한 바로 위 — 그 자체로는 k1 을 푸는 올바른 JSON 이다(공백 채움)
        $big = self::doc('k1');
        $big = substr($big, 0, -1) . str_repeat(' ', JwksStore::JWKS_MAX_BYTES + 1 - strlen($big)) . '}';
        self::assertSame(JwksStore::JWKS_MAX_BYTES + 1, strlen($big));
        self::assertIsArray(json_decode($big, true));
        $cache->data[self::key()] = $big;
        $http = self::http([new Response(200, [], self::doc('k1'))]);

        self::store($http, $cache)->getKeyByKid('k1');
        self::assertSame(1, $http->calls);
    }

    /** @return array<string, array{ResponseInterface}> */
    public static function failedFetches(): array
    {
        return [
            'HTTP 503' => [new Response(503, [], self::doc('k1'))],
            'empty key set' => [new Response(200, [], '{"keys":[]}')],
            'oversized body' => [new Response(200, [], str_repeat(' ', JwksStore::JWKS_MAX_BYTES + 1))],
        ];
    }

    #[DataProvider('failedFetches')]
    public function testJwksPsrCacheIsNotWrittenWhenTheFetchFails(ResponseInterface $response): void
    {
        $cache = new ArrayCache();
        try {
            self::store(self::http([$response]), $cache)->getKeyByKid('k1');
            self::fail('the fetch must fail');
        } catch (KeycloakTransportError) {
        }
        self::assertSame(0, $cache->sets);
        self::assertSame([], $cache->data);
    }

    public function testJwksPsrCacheKeyIsPortableAcrossPsr16Implementations(): void
    {
        // PSR-16 §1.2.1: 구현이 반드시 받아야 하는 키는 `A-Z a-z 0-9 _ .` 로 64 자까지다
        $k = self::key();
        self::assertMatchesRegularExpression('/\A[A-Za-z0-9_.]{1,64}\z/', $k);
        self::assertStringStartsWith('kcsdk.jwks.', $k);
        self::assertStringStartsWith(substr($k, strlen('kcsdk.jwks.')), hash('sha256', self::URI));
        $other = self::cacheKeyOf(new JwksStore(self::URI . 'x', self::http([]), new HttpFactory(), cache: new ArrayCache()));
        self::assertNotSame($k, $other);
    }

    public function testJwksPsrCacheWithoutACacheBehavesAsBefore(): void
    {
        $http = self::http([new Response(200, [], self::doc('k1')), new Response(200, [], self::doc('k1'))]);
        self::store($http, null)->getKeyByKid('k1');
        self::store($http, null)->getKeyByKid('k1');
        self::assertSame(2, $http->calls);
    }

    public function testJwksPsrCacheReachesTheStoreThroughKeycloakClientCreate(): void
    {
        $cache = new ArrayCache();
        $client = KeycloakClient::create(new KeycloakConfig(serverUrl: 'http://kc:8080', realm: 'r', clientId: 'c'), $cache);
        $validator = (new \ReflectionProperty($client->auth(), 'validator'))->getValue($client->auth());
        self::assertIsObject($validator);
        $store = (new \ReflectionProperty($validator, 'jwks'))->getValue($validator);
        self::assertInstanceOf(JwksStore::class, $store);
        self::assertSame($cache, (new \ReflectionProperty($store, 'cache'))->getValue($store));
    }
}

final class CountingHttp implements ClientInterface
{
    public int $calls = 0;

    /** @param list<ResponseInterface> $responses */
    public function __construct(private array $responses) {}

    public function sendRequest(RequestInterface $request): ResponseInterface
    {
        $this->calls++;
        $r = array_shift($this->responses);
        if ($r === null) {
            throw new \LogicException('unexpected JWKS request');
        }

        return $r;
    }
}

/** 시험용 PSR-16 — get/set 만 SDK 가 부른다. 나머지는 인터페이스를 채운다. */
final class ArrayCache implements CacheInterface
{
    /** @var array<string, mixed> */
    public array $data = [];
    /** @var list<\DateInterval|int|null> */
    public array $ttls = [];
    public int $gets = 0;
    public int $sets = 0;

    public function get(string $key, mixed $default = null): mixed
    {
        $this->gets++;

        return $this->data[$key] ?? $default;
    }

    public function set(string $key, mixed $value, \DateInterval|int|null $ttl = null): bool
    {
        $this->sets++;
        $this->data[$key] = $value;
        $this->ttls[] = $ttl;

        return true;
    }

    public function delete(string $key): bool
    {
        unset($this->data[$key]);

        return true;
    }

    public function clear(): bool
    {
        $this->data = [];

        return true;
    }

    /** @return iterable<string, mixed> */
    public function getMultiple(iterable $keys, mixed $default = null): iterable
    {
        $out = [];
        foreach ($keys as $k) {
            $out[$k] = $this->get($k, $default);
        }

        return $out;
    }

    /** @param iterable<string, mixed> $values */
    public function setMultiple(iterable $values, \DateInterval|int|null $ttl = null): bool
    {
        foreach ($values as $k => $v) {
            $this->set($k, $v, $ttl);
        }

        return true;
    }

    public function deleteMultiple(iterable $keys): bool
    {
        foreach ($keys as $k) {
            $this->delete($k);
        }

        return true;
    }

    public function has(string $key): bool
    {
        return array_key_exists($key, $this->data);
    }
}

final class CacheArgumentError extends \InvalidArgumentException implements \Psr\SimpleCache\InvalidArgumentException {}

/** 백엔드가 죽은 캐시 — get·set 이 모두 던진다. */
final class ThrowingCache implements CacheInterface
{
    public int $gets = 0;
    public int $sets = 0;

    public function __construct(private readonly \Throwable $e) {}

    public function get(string $key, mixed $default = null): mixed
    {
        $this->gets++;

        throw $this->e;
    }

    public function set(string $key, mixed $value, \DateInterval|int|null $ttl = null): bool
    {
        $this->sets++;

        throw $this->e;
    }

    public function delete(string $key): bool
    {
        throw $this->e;
    }

    public function clear(): bool
    {
        throw $this->e;
    }

    public function getMultiple(iterable $keys, mixed $default = null): iterable
    {
        throw $this->e;
    }

    public function setMultiple(iterable $values, \DateInterval|int|null $ttl = null): bool
    {
        throw $this->e;
    }

    public function deleteMultiple(iterable $keys): bool
    {
        throw $this->e;
    }

    public function has(string $key): bool
    {
        throw $this->e;
    }
}
