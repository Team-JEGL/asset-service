package com.github.teamjegl.asset

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File

object TestDatabase {
    private val postgres =
        PostgreSQLContainer("postgres:17.7-alpine")
            .apply { setCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300") }
            .apply { start() }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl)
        registry.add("spring.datasource.username", postgres::getUsername)
        registry.add("spring.datasource.password", postgres::getPassword)
        registry.add("spring.datasource.hikari.maximum-pool-size") { 10 }
        registry.add("asset.kafka.enabled") { false }
        registry.add("asset.security.issuer", MockIssuer::issuer)
        registry.add("asset.security.jwk-set-uri", MockIssuer::jwks)
    }
}

/** Validates real HTTP payloads against component schemas in contracts/openapi/asset-core.openapi.yaml. */
object OpenApiContract {
    private val document: JsonNode = YAMLMapper().readTree(File("contracts/openapi/asset-core.openapi.yaml"))
    private val json = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)

    fun violations(
        schema: String,
        body: String,
    ): List<String> {
        val root = document.deepCopy<ObjectNode>()
        root.put("\$schema", "https://json-schema.org/draft/2020-12/schema")
        root.put("\$ref", "#/components/schemas/$schema")
        return factory.getSchema(root).validate(json.readTree(body)).map { it.message }
    }
}

/** Validates serialized V41-C2 admin audit records against contracts/schemas/admin-audit-record.schema.json. */
object AdminAuditContract {
    private val json = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val schema = factory.getSchema(json.readTree(File("contracts/schemas/admin-audit-record.schema.json")))

    fun violations(body: String): List<String> = schema.validate(json.readTree(body)).map { it.message }
}

/** Validates RFC 9457 Problem Details against platform-common common-contracts problem-details.schema.json. */
object ProblemContract {
    private val json = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val schema =
        factory.getSchema(
            json.readTree(
                requireNotNull(javaClass.getResourceAsStream("/schemas/problem-details.schema.json")) {
                    "Missing /schemas/problem-details.schema.json from common-contracts"
                },
            ),
        )

    fun violations(body: String): List<String> = schema.validate(json.readTree(body)).map { it.message }
}
