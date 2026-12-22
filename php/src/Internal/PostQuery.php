<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Internal;

use Fschmtt\Keycloak\Http\Method;
use Fschmtt\Keycloak\Http\Query;

/**
 * A fschmtt query sent as POST with no body — for the one admin POST whose answer the facade returns
 * (`clients()->regenerateSecret()`). fschmtt has commands, which drop the response, and queries, which are GET; its
 * `QueryExecutor` sends the method the query names.
 *
 * ⚠️ Send it inside `Admin\ErrorTranslation::read`: `AdminResponseBody` receives the 2xx body of a POST for a facade read only.
 *
 * @internal
 */
final class PostQuery extends Query
{
    public function getMethod(): Method
    {
        return Method::POST;
    }
}
