<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Internal;

use Composer\InstalledVersions;

/**
 * The User-Agent of every request the SDK's own clients send: `keycloak-sdk-php/<version>`, or the name alone when the
 * installed version is not a number. The tag is the version of a Composer package (composer.json holds none), so it is read
 * from what Composer installed.
 *
 * @internal
 */
final class UserAgent
{
    private const NAME = 'keycloak-sdk-php';

    public static function value(): string
    {
        // 컴포저의 클래스가 없는 적재(직접 만든 오토로더 · phar)에서도 요청은 나가야 한다.
        $installed = class_exists(InstalledVersions::class) && InstalledVersions::isInstalled('xzawed/keycloak-sdk');

        return self::of($installed ? InstalledVersions::getPrettyVersion('xzawed/keycloak-sdk') : null);
    }

    // `dev-feature/x` 같은 가지 이름은 판이 아니다 — 숫자로 시작하는 것만 싣는다.
    public static function of(?string $version): string
    {
        $version = preg_replace('/\\Av(?=[0-9])/', '', $version ?? '');

        return preg_match('/\\A[0-9][0-9A-Za-z.+-]*\\z/', (string) $version) === 1 ? self::NAME . '/' . $version : self::NAME;
    }
}
