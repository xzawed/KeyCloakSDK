<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit;

use Fschmtt\Keycloak\Http\Criteria;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Exception\KeycloakAdminError;
use Xzawed\Keycloak\Exception\KeycloakAuthError;
use Xzawed\Keycloak\KeycloakClient;
use Xzawed\Keycloak\KeycloakConfig;

/**
 * [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against scripts/test/iact-idp.mjs
 * (IACT_URL). One line per (call, cell) to STDOUT: IACT|php|<call>|<cell>|<outcome>.
 */
final class IactMeasureTest extends TestCase
{
    private const INTRO = [
        'i0', 'i1', 'i2', 'i3', 'i4', 'i5', 'i6', 'i7', 'i8',
        's0', 's1', 's2', 's3', 's4', 's5', 's6', 's7', 's8', 's9', 'u1', 'u2', 'v1', 'v2', 'v3', 'x2',
        'z1', 'z2', 'z3', 'z4', 'f1', 'f2', 'f3', 'f4', 'f5', 'f6', 'f7', 'f8', 'f9', 'k1', 'k2', 'k3', 'k4', 'm1', 'm2', 'm3', 'm4', 'm5', 'm6', 'm7', 'm8', 'm9', 'k5', 'k6', 'm0',
    ];
    private const RCELLS = [
        'r0', 'r1', 'r2', 'r3', 'r4', 'r5', 'r6', 'r7', 'r8', 'r9', 't1', 't2', 'w1', 'w2', 'w3', 'x1',
        'y1', 'y2', 'y3', 'y4', 'e1', 'e2', 'e3', 'e4', 'e5', 'e6', 'e7', 'e8', 'e9', 'g1', 'g2', 'g3', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'd1', 'd2', 'd3', 'd4', 'd5', 'd6', 'n1', 'n2', 'n3', 'n4', 'd7', 'd8', 'd9', 'h7', 'h8', 'd0',
    ];
    private const ADMIN = [
        'a0', 'a1', 'a2', 'a3', 'a4', 'a5', 'a6', 'a7', 'a8', 'a9', 'b0', 'b1', 'b2', 'b3',
        'r0', 'r1', 'r2', 'r3', 'r4', 'r5', 'r6', 'r7', 'r8', 'r9', 't1', 't2', 'w1', 'w2', 'w3', 'x1',
        'y1', 'y2', 'y3', 'y4', 'e1', 'e2', 'e3', 'e4', 'e5', 'e6', 'e7', 'e8', 'e9', 'g1', 'g2', 'g3', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'd1', 'd2', 'd3', 'd4', 'd5', 'd6', 'n1', 'n2', 'n3', 'n4', 'd7', 'd8', 'd9', 'h7', 'h8', 'd0',
    ];

    private static function err(\Throwable $e): string
    {
        if ($e instanceof KeycloakAuthError) {
            return $e::class . '|code=' . ($e->oauthError ?? '') . '|msg=' . $e->getMessage();
        }
        if ($e instanceof KeycloakAdminError) {
            return $e::class . '|code=|status=' . var_export($e->getStatusCode(), true) . '|msg=' . $e->getMessage();
        }

        return $e::class . '|code=|msg=' . $e->getMessage();
    }

    public function testMeasure(): void
    {
        $url = getenv('IACT_URL');
        if (!is_string($url) || '' === $url) {
            self::markTestSkipped('IACT_URL unset');
        }
        $lines = [];
        foreach (self::INTRO as $cell) {
            $kc = KeycloakClient::create(new KeycloakConfig(serverUrl: $url, realm: 'ia' . $cell, clientId: 'app', clientSecret: 's3cr3t-value'));
            try {
                $r = $kc->auth()->introspect('tok-ia');
                $line = 'ok|active=' . var_export($r->active, true) . '/sub=' . var_export($r->claims['sub'] ?? 'absent', true) . '/username=' . var_export($r->username, true);
            } catch (\Throwable $e) {
                $line = self::err($e);
            }
            $lines[] = "IACT|php|auth()->introspect|$cell|$line";
        }
        foreach (self::ADMIN as $cell) {
            $kc = KeycloakClient::create(new KeycloakConfig(serverUrl: $url, realm: 'ia' . $cell, clientId: 'app', clientSecret: 's3cr3t-value'));
            try {
                $users = $kc->admin()->users()->search(new Criteria(['first' => 0, 'max' => 1]));
                $line = 'ok|users=' . $users->count();
            } catch (\Throwable $e) {
                $line = self::err($e);
            }
            $lines[] = "IACT|php|admin()->users()->search|$cell|$line";
        }
        foreach (self::RCELLS as $cell) {
            $kc = KeycloakClient::create(new KeycloakConfig(serverUrl: $url, realm: 'ia' . $cell, clientId: 'app', clientSecret: 's3cr3t-value'));
            try {
                $ts = $kc->auth()->clientCredentialsToken();
                $line = 'ok|access_token=' . $ts->accessToken;
            } catch (\Throwable $e) {
                $line = self::err($e);
            }
            $lines[] = "IACT|php|auth.clientCredentials|$cell|$line";
        }
        fwrite(STDOUT, implode("\n", $lines) . "\n");
        self::assertCount(176, $lines);
    }
}
