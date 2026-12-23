<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Internal;

use Xzawed\Keycloak\Exception\KeycloakConfigError;

/**
 * The parameters a caller adds to the authorization URL (`login_hint`, `prompt`, `kc_idp_hint`, …) — checked before the state,
 * the PKCE verifier or the nonce exist, with the rules, order and messages the nine SDKs share. @internal
 *
 * Each entry, in the given order: the name is one or more of `A-Z a-z 0-9 . _ ~ -`; it is not one the SDK sets or one that
 * would only leak or redirect the answer (RESERVED); it does not repeat an earlier one; its value is a string PCRE reads as
 * UTF-8. Names are compared after ASCII lower-casing, because Keycloak compares them ignoring case and refuses a repeat — and
 * they are ASCII only because its Java folds U+017F to `S`, so that letter followed by `tate` would collide with `state`.
 *
 * A refusal is a KeycloakConfigError with no cause that quotes neither a malformed name nor any value.
 */
final class ExtraAuthorizationParams
{
    private const RESERVED = [
        'response_type', 'client_id', 'redirect_uri', 'scope', 'state', 'nonce', 'code_challenge', 'code_challenge_method',
        'request', 'request_uri', 'response_mode', 'client_secret', 'client_assertion', 'client_assertion_type', 'code_verifier',
    ];

    /**
     * @param array<mixed> $extraParams
     * @return array<string> the same entries — a name such as `5` is an int key here, as in any PHP array
     */
    public static function check(#[\SensitiveParameter] array $extraParams): array
    {
        $accepted = [];
        $seen = [];
        foreach ($extraParams as $key => $value) {
            $name = (string) $key;   // PHP turned a numeric-string key into an int
            // `D`: without it `$` also matches before a trailing newline.
            if (preg_match('/^[A-Za-z0-9._~-]+$/D', $name) !== 1) {
                throw new KeycloakConfigError('invalid extra authorization parameter name');
            }
            $folded = strtolower($name);   // ASCII only, whatever the locale, since PHP 8.2
            if (\in_array($folded, self::RESERVED, true)) {
                throw new KeycloakConfigError('extra authorization parameter not allowed: ' . $name);
            }
            if (isset($seen[$folded])) {
                throw new KeycloakConfigError('duplicate extra authorization parameter: ' . $name);
            }
            $seen[$folded] = true;
            // preg_match, not mb_check_encoding: ext-mbstring is not a required extension (`PathSegment`).
            if (!\is_string($value) || preg_match('//u', $value) !== 1) {
                throw new KeycloakConfigError('invalid value for extra authorization parameter: ' . $name);
            }
            $accepted[$name] = $value;
        }

        return $accepted;
    }
}
