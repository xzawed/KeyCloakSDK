<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Internal;

/**
 * Narrows a decoded JSON value to a string — a string as it is, an int · float · bool as PHP's `(string)` cast, anything
 * else (null, array, object) as `''`. The one copy behind token responses (`TokenSet`, `AuthClient`), introspection
 * (`IntrospectionResult`) and JWT claims (`JwtValidator`), which each carried their own — and the same for an array's
 * string keys ({@see self::stringKeyed()}). And a decoded float to an int ({@see self::toInt()}).
 *
 * @internal
 */
final class Scalar
{
    public static function toStr(mixed $v): string
    {
        return match (true) {
            \is_string($v) => $v,
            \is_int($v), \is_float($v), \is_bool($v) => (string) $v,
            default => '',
        };
    }

    /** A float as an int, held at the int range's ends — `(int)` wraps or gives 0 past them (`1e19`, `INF`). NaN is 0. */
    public static function toInt(float $v): int
    {
        return match (true) {
            $v >= PHP_INT_MAX => PHP_INT_MAX,
            $v <= PHP_INT_MIN => PHP_INT_MIN,
            default => (int) $v,
        };
    }

    /**
     * `$a` without its integer keys — `json_decode(..., true)` types its keys only as `array-key`, and a numeric-string
     * key (a non-standard claim name like `"1"`) arrives as an int. Token, introspection, JWKS and JWT members are named
     * by strings, so dropping the rest narrows the array to `array<string, mixed>`.
     *
     * @param array<array-key, mixed> $a
     * @return array<string, mixed>
     */
    public static function stringKeyed(array $a): array
    {
        $out = [];
        foreach ($a as $k => $v) {
            if (\is_string($k)) {
                $out[$k] = $v;
            }
        }

        return $out;
    }
}
