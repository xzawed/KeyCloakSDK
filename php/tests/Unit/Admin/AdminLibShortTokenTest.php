<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit\Admin;

use Lcobucci\JWT\Encoding\JoseEncoder;
use Lcobucci\JWT\Token;
use Lcobucci\JWT\Token\Parser;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Internal\AdminTokenStorage;

/**
 * The admin token cache's lead — the clock skew (30 s) when the token lives longer than that, else half its lifetime (rounded
 * down); registry `admin-lib-token-min-validity-30`, the rule the other providers took in `token-cache-margin-is-clock-skew`
 * (Go `cacheLifetime`).
 *
 * fschmtt re-grants when the stored token's `exp` is within a fixed 30 s (`Http\Client::isAuthorized` asks the token
 * `isExpired(now + 30 s)`), so a token living 30 s or less was expired as soon as it was stored — every admin facade call made
 * a new client-credentials grant (measured: a 20 s token, two facade calls, two grants). fschmtt never reads `expires_in`; its
 * clock is the access token's `exp`, so the lifetime here is `exp` less the time the token is stored.
 *
 * The storage rows ask the stored token what fschmtt asks it (`isExpired(now + 30 s)`) at chosen instants; they stay more than
 * a second off each boundary because `exp` and the clock are whole seconds.
 */
final class AdminLibShortTokenTest extends TestCase
{
    use FakeBearerIdp;

    protected function setUp(): void
    {
        self::forgetRequests();
    }

    /** Two facade calls in a row with a 20 s token make one grant — the second call reuses the token. */
    public function testAdminLibShortTokenIsReusedByTheNextFacadeCall(): void
    {
        self::serve(self::jwt('a', time() + 20), 200, '[]', 20);
        $admin = self::admin();

        $admin->users()->search();
        $admin->users()->search();

        self::assertSame(1, self::grants(), 'a 20 s token was granted anew by the next facade call');
        self::assertCount(2, self::adminRequests());
    }

    /** A 20 s token — lead 10 s: fschmtt keeps it for 10 s, then grants anew. */
    public function testAdminLibShortTokenCachedUntilHalfItsLifetime(): void
    {
        $now = time();
        $stored = self::store($now + 20);

        self::assertFalse(self::askedAt($stored, $now + 8), 'expired 8 s in, before the 10 s lead');
        self::assertTrue(self::askedAt($stored, $now + 11), 'still cached 11 s in, past half its lifetime');
    }

    /** A 30 s token (equal to the skew) — lead 15 s. At or below the skew it is half. */
    public function testAdminLibShortTokenAtTheSkewUsesHalf(): void
    {
        $now = time();
        $stored = self::store($now + 30);

        self::assertFalse(self::askedAt($stored, $now + 13), 'expired 13 s in, before the 15 s lead');
        self::assertTrue(self::askedAt($stored, $now + 16));
    }

    /** A 60 s token keeps fschmtt's 30 s lead — a token longer than the skew behaves as before. */
    public function testAdminLibShortTokenLongTokenKeepsTheThirtySecondLead(): void
    {
        $now = time();
        $stored = self::store($now + 60);

        self::assertFalse(self::askedAt($stored, $now + 28));
        self::assertTrue(self::askedAt($stored, $now + 31), 'still cached 31 s in, past the 30 s lead');
    }

    /** A token already at or past its `exp` is not cached, as before; one with no `exp` is cached as fschmtt caches it. */
    public function testAdminLibShortTokenUnknownLifetimeKeepsTheLibraryBehaviour(): void
    {
        $now = time();

        self::assertTrue(self::askedAt(self::store($now), $now));
        self::assertTrue(self::askedAt(self::store($now - 5), $now));
        $storage = new AdminTokenStorage();
        $storage->storeAccessToken(self::parse(self::noExp()));
        self::assertFalse(self::askedAt($storage->retrieveAccessToken(), $now), 'a token with no exp was expired');
    }

    /** The stored token still sends the bytes the IdP gave — `toString()` is the bearer fschmtt puts on the request. */
    public function testAdminLibShortTokenSendsTheGrantedBytes(): void
    {
        $jwt = self::jwt('a', time() + 20);
        $storage = new AdminTokenStorage();
        $storage->storeAccessToken(self::parse($jwt));

        self::assertSame($jwt, $storage->retrieveAccessToken()?->toString());
    }

    // ── tools ──

    /** What the storage hands fschmtt for an access token whose `exp` is `$exp`. */
    private static function store(int $exp): ?Token
    {
        $storage = new AdminTokenStorage();
        $storage->storeAccessToken(self::parse(self::jwt('a', $exp)));

        return $storage->retrieveAccessToken();
    }

    /** fschmtt's question (`Http\Client::isAuthorized`) asked at the instant `$at`: is the token expired at `$at + 30 s`? */
    private static function askedAt(?Token $token, int $at): bool
    {
        self::assertNotNull($token);

        return $token->isExpired((new \DateTimeImmutable('@' . $at))->add(new \DateInterval('PT30S')));
    }

    /** @param non-empty-string $jwt */
    private static function parse(string $jwt): Token
    {
        return (new Parser(new JoseEncoder()))->parse($jwt);
    }

    /** @return non-empty-string */
    private static function noExp(): string
    {
        return 'eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.' . rtrim(strtr(base64_encode('{"jti":"n"}'), '+/', '-_'), '=') . '.c2ln';
    }
}
