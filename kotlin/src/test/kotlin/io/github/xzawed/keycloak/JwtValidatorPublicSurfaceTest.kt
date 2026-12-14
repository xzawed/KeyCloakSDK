package io.github.xzawed.keycloak

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

// §4: Nimbus types stay behind the facade. The one public JwtValidator signature that carried one — the 4-argument
// forRealm(…, allowedAlgs: Set<JWSAlgorithm>) — is deprecated (removed in 2.0); every other public signature, on the class
// and on its companion, must be Nimbus-free. Skipped: synthetic bridges (forRealm$default — the compiler's) and `internal`
// members, which are public in bytecode only under a module-mangled name (`…$io_github_xzawed_keycloak_sdk_kotlin`).
// Kotlin's @Deprecated is read as kotlin.Deprecated — the compiler does not add java.lang.Deprecated.
class JwtValidatorPublicSurfaceTest {
    @Test
    fun `public non-deprecated signatures carry no Nimbus type`() {
        val leaks =
            listOf(JwtValidator::class.java, JwtValidator.Companion::class.java).flatMap { type ->
                type.declaredMethods
                    .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name }
                    .filterNot { it.isAnnotationPresent(Deprecated::class.java) }
                    .flatMap { m ->
                        (m.genericParameterTypes.toList() + m.genericReturnType)
                            .filter { it.typeName.contains("com.nimbusds") }
                            .map { "$m → ${it.typeName}" }
                    }
            }
        assertEquals(emptyList(), leaks)
    }

    @Test
    fun `a Nimbus-free forRealm exists and is not deprecated`() {
        val m =
            JwtValidator.Companion::class.java.getMethod(
                "forRealm",
                OidcEndpoints::class.java,
                KeycloakConfig::class.java,
                String::class.java,
            )
        assertFalse(m.isAnnotationPresent(Deprecated::class.java))
    }
}
