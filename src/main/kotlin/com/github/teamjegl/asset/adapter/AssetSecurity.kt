package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.AssetProperties
import com.github.teamjegl.asset.domain.isUuid7
import com.nimbusds.jwt.SignedJWT
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTypeValidator
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import java.time.Clock

@Configuration(proxyBeanMethods = false)
class AssetSecurity(
    private val settings: AssetProperties,
    private val clock: Clock,
) {
    @Bean
    fun jwtDecoder(): NimbusJwtDecoder {
        val builder =
            if (settings.security.jwkSetUri.isBlank()) {
                NimbusJwtDecoder.withIssuerLocation(settings.security.issuer)
            } else {
                NimbusJwtDecoder.withJwkSetUri(settings.security.jwkSetUri)
            }
        val decoder = builder.jwsAlgorithm(SignatureAlgorithm.RS256).build()
        val tokenType = JwtTypeValidator("at+jwt", "application/at+jwt", "JWT").apply { setAllowEmpty(true) }
        val standard =
            JwtValidators.createDefaultWithValidators(JwtIssuerValidator(settings.security.issuer), tokenType)
        decoder.setJwtValidator { jwt ->
            val result = standard.validate(jwt)
            if (result.hasErrors()) result else validateClaims(jwt)
        }
        return decoder
    }

    @Bean
    fun security(
        http: HttpSecurity,
        problems: Problems,
    ): SecurityFilterChain {
        http
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                it
                    .requestMatchers(HttpMethod.GET, "/api/v1/me/inventory", "/api/v1/me/inventory/{itemId}")
                    .access(userAccess("asset.inventory:read"))
                it
                    .requestMatchers(HttpMethod.POST, "/api/v1/me/inventory/{itemId}/lock")
                    .access(userAccess("asset.inventory:write"))
                it
                    .requestMatchers(HttpMethod.DELETE, "/api/v1/me/inventory/{itemId}/lock")
                    .access(userAccess("asset.inventory:write"))
                it
                    .requestMatchers(HttpMethod.POST, "/api/v1/admin/items/grants")
                    .access(adminAccess("asset.item:grant"))
                it
                    .requestMatchers(HttpMethod.POST, "/api/v1/internal/wallets/issuances")
                    .access(serviceAccess("asset.wallet:issue"))
                it
                    .requestMatchers(HttpMethod.POST, "/api/v1/internal/wallets/debits")
                    .access(serviceAccess("asset.wallet:debit"))
                it
                    .requestMatchers(HttpMethod.GET, "/api/v1/internal/users/{userId}/wallet/balances")
                    .access(serviceAccess("asset.wallet:read"))
                it.anyRequest().denyAll()
            }.oauth2ResourceServer {
                it.jwt { }
                it.authenticationEntryPoint { request, response, _ ->
                    val missing = request.getHeader("Authorization").isNullOrBlank()
                    response.setHeader("WWW-Authenticate", if (missing) "Bearer" else "Bearer error=\"invalid_token\"")
                    problems.write(request, response, 401, "AUTH_UNAUTHENTICATED")
                }
                it.accessDeniedHandler { request, response, _ ->
                    val scope = request.getAttribute(ATTR_REQUIRED_SCOPE) as? String
                    val denyCode = request.getAttribute(ATTR_DENY_CODE) as? String
                    val code =
                        when {
                            scope != null -> {
                                response.setHeader(
                                    "WWW-Authenticate",
                                    "Bearer error=\"insufficient_scope\", scope=\"$scope\"",
                                )
                                "AUTH_INSUFFICIENT_SCOPE"
                            }

                            denyCode != null -> {
                                denyCode
                            }

                            else -> {
                                "AUTH_FORBIDDEN"
                            }
                        }
                    problems.write(request, response, 403, code)
                }
            }
        return http.build()
    }

    private fun userAccess(scope: String) = scopedAccess(scope, ::isUserToken)

    private fun serviceAccess(scope: String) =
        scopedAccess(scope) { jwt ->
            jwt.subject == jwt.claims["client_id"] && userClaims.none(jwt.claims::containsKey)
        }

    private fun scopedAccess(
        scope: String,
        accepts: (Jwt) -> Boolean,
    ): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val token = authentication.get() as? JwtAuthenticationToken
            val granted =
                when {
                    token == null -> {
                        false
                    }

                    !accepts(token.token) -> {
                        context.request.setAttribute(ATTR_DENY_CODE, "AUTH_FORBIDDEN")
                        false
                    }

                    !hasScope(token, scope) -> {
                        context.request.setAttribute(ATTR_REQUIRED_SCOPE, scope)
                        false
                    }

                    else -> {
                        true
                    }
                }
            AuthorizationDecision(granted)
        }

    private fun adminAccess(scope: String): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val token = authentication.get() as? JwtAuthenticationToken
            val granted =
                when {
                    token == null -> {
                        false
                    }

                    !isUserToken(token.token) -> {
                        context.request.setAttribute(ATTR_DENY_CODE, "AUTH_FORBIDDEN")
                        false
                    }

                    !hasScope(token, scope) -> {
                        context.request.setAttribute(ATTR_REQUIRED_SCOPE, scope)
                        false
                    }

                    !hasMfa(token.token) -> {
                        context.request.setAttribute(ATTR_DENY_CODE, "AUTH_MFA_REQUIRED")
                        false
                    }

                    else -> {
                        true
                    }
                }
            AuthorizationDecision(granted)
        }

    private fun hasScope(
        token: JwtAuthenticationToken,
        scope: String,
    ): Boolean = token.authorities.any { it.authority == "SCOPE_$scope" }

    private fun isUserToken(jwt: Jwt): Boolean =
        isUuid7(jwt.subject) &&
            jwt.subject != jwt.getClaimAsString("client_id") &&
            userClaims.all(jwt.claims::containsKey)

    private fun hasMfa(jwt: Jwt): Boolean = (jwt.claims["amr"] as? Collection<*>)?.any { it == "mfa" } == true

    private fun validateClaims(jwt: Jwt): OAuth2TokenValidatorResult {
        val raw = SignedJWT.parse(jwt.tokenValue).payload.toJSONObject()
        val valid =
            (jwt.headers["kid"] as? String)?.isNotBlank() == true &&
                jwt.audience.orEmpty().contains(settings.security.audience) &&
                validLifetime(jwt) &&
                raw.nonemptyString("sub", 255) &&
                raw.nonemptyString("client_id", 255) &&
                raw.nonemptyString("jti", 255) &&
                raw["scope"] is String
        return if (valid) {
            OAuth2TokenValidatorResult.success()
        } else {
            OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
        }
    }

    private fun validLifetime(jwt: Jwt): Boolean {
        val issued = jwt.issuedAt
        val expires = jwt.expiresAt
        val now = clock.instant()
        return issued != null &&
            expires != null &&
            issued <= now.plusSeconds(60) &&
            expires > issued &&
            expires <= issued.plusSeconds(900)
    }

    private fun Map<String, Any?>.nonemptyString(
        name: String,
        max: Int,
    ): Boolean = (get(name) as? String)?.let { it.isNotBlank() && it.length <= max } == true

    private companion object {
        const val ATTR_REQUIRED_SCOPE = "asset.requiredScope"
        const val ATTR_DENY_CODE = "asset.denyCode"
        val userClaims = setOf("roles", "auth_time", "amr", "sid")
    }
}
