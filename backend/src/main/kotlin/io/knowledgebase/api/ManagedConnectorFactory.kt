package io.knowledgebase.api

import io.knowledgebase.connectors.BasicSecretAuthorization
import io.knowledgebase.connectors.BearerSecretAuthorization
import io.knowledgebase.connectors.EnvironmentSecretProvider
import io.knowledgebase.connectors.SecretProvider
import io.knowledgebase.connectors.SecretReference
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.confluence.ConfluenceApiTransport
import io.knowledgebase.connectors.confluence.ConfluenceApiTransportConfig
import io.knowledgebase.connectors.confluence.ConfluenceConnector
import io.knowledgebase.connectors.confluence.ConfluenceConnectorConfig
import io.knowledgebase.connectors.jira.JiraApiTransport
import io.knowledgebase.connectors.jira.JiraApiTransportConfig
import io.knowledgebase.connectors.jira.JiraConnector
import io.knowledgebase.connectors.jira.JiraConnectorConfig
import io.knowledgebase.connectors.slack.SlackApiTransport
import io.knowledgebase.connectors.slack.SlackApiTransportConfig
import io.knowledgebase.connectors.slack.SlackConnector
import io.knowledgebase.connectors.slack.SlackConnectorConfig
import io.knowledgebase.connectors.slack.ExtractiveSlackThreadDistiller
import io.knowledgebase.connectors.slack.SlackThreadDistiller
import io.ktor.client.HttpClient

data class ManagedSlackConnectorConfig(
    val connector: SlackConnectorConfig,
    val tokenSecretReference: SecretReference,
    val apiBaseUrl: String = SlackApiTransportConfig().apiBaseUrl,
)

data class ManagedConfluenceConnectorConfig(
    val connector: ConfluenceConnectorConfig,
    val usernameSecretReference: SecretReference,
    val apiTokenSecretReference: SecretReference,
)

data class ManagedJiraConnectorConfig(
    val connector: JiraConnectorConfig,
    val usernameSecretReference: SecretReference,
    val apiTokenSecretReference: SecretReference,
)

interface ManagedConnectorFactory {
    fun slack(config: ManagedSlackConnectorConfig): SourceConnector

    fun confluence(config: ManagedConfluenceConnectorConfig): SourceConnector

    fun jira(config: ManagedJiraConnectorConfig): SourceConnector
}

/** Runtime factory: references are resolved from the process environment only when a request is made. */
class EnvironmentManagedConnectorFactory(
    private val client: HttpClient,
    private val secrets: SecretProvider = EnvironmentSecretProvider(),
    private val slackThreadDistiller: SlackThreadDistiller = ExtractiveSlackThreadDistiller(),
    private val slackDistillationGeneration: String = "extractive-v1",
    private val slackRetryFallbackDistillation: Boolean = false,
) : ManagedConnectorFactory {
    override fun slack(config: ManagedSlackConnectorConfig): SourceConnector = SlackConnector(
        config = config.connector,
        transport = SlackApiTransport(
            client = client,
            authorization = BearerSecretAuthorization(secrets, config.tokenSecretReference),
            config = SlackApiTransportConfig(apiBaseUrl = config.apiBaseUrl),
        ),
        threadDistiller = slackThreadDistiller,
        distillationGeneration = slackDistillationGeneration,
        retryFallbackDistillation = slackRetryFallbackDistillation,
    )

    override fun confluence(config: ManagedConfluenceConnectorConfig): SourceConnector = ConfluenceConnector(
        config = config.connector,
        transport = ConfluenceApiTransport(
            client = client,
            authorization = BasicSecretAuthorization(
                secrets,
                config.usernameSecretReference,
                config.apiTokenSecretReference,
            ),
            config = ConfluenceApiTransportConfig(requireNotNull(config.connector.baseUrl)),
        ),
    )

    override fun jira(config: ManagedJiraConnectorConfig): SourceConnector = JiraConnector(
        config = config.connector,
        transport = JiraApiTransport(
            client = client,
            authorization = BasicSecretAuthorization(
                secrets,
                config.usernameSecretReference,
                config.apiTokenSecretReference,
            ),
            config = JiraApiTransportConfig(requireNotNull(config.connector.baseUrl)),
        ),
    )
}
