<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Internal;

use Xzawed\Keycloak\Exception\KeycloakConfigError;

/**
 * The one rule for a realm name — `KeycloakConfig`'s `realm` and `AdminClient::forRealm()` both go through it, so the same
 * name is refused with the same error and message in both places. What passes is sent as `RealmSegment` encodes it.
 *
 * @internal
 */
final class RealmName
{
    public static function check(string $realm): void
    {
        if (trim($realm) === '') {
            throw new KeycloakConfigError('realm is required');
        }
        // 정확히 "." · ".." 는 URL 경로의 dot-segment 라 realm 이 경로에서 접혀 사라진다(GET /admin/users/u1). 그 밖의 값은 건드리지 않는다.
        if ($realm === '.' || $realm === '..') {
            throw new KeycloakConfigError('realm cannot be "." or ".."');
        }
    }
}
