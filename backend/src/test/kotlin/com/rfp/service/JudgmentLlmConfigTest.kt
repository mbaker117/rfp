package com.rfp.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class JudgmentLlmConfigTest {

    private val context = ApplicationContextRunner().withUserConfiguration(JudgmentLlmConfig::class.java)

    @Test
    fun `a blank provider, which is the default configuration, starts without a judgment client`() {
        context.withPropertyValues("rfp.llm.judgment.provider=").run {
            assertThat(it).hasNotFailed().doesNotHaveBean(JudgmentLlmClient::class.java)
        }
        context.run { assertThat(it).hasNotFailed().doesNotHaveBean(JudgmentLlmClient::class.java) }
    }

    @Test
    fun `a named provider creates one and an unknown provider is refused`() {
        context.withPropertyValues("rfp.llm.judgment.provider=anthropic", "rfp.llm.api-key=k").run {
            assertThat(it).hasSingleBean(JudgmentLlmClient::class.java)
        }
        context.withPropertyValues("rfp.llm.judgment.provider=nobody").run { assertThat(it).hasFailed() }
    }
}
