package io.hndrs.stripe

import io.hndrs.autoconfiguration.StripeWebhookAutoConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

class AccountResolutionTest : FunSpec({
    val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(StripeWebhookAutoConfiguration::class.java))
        .withPropertyValues("hndrs.stripe.api-key=sk_test_example")
        .withUserConfiguration(MerchantResolver::class.java, OtherResolvers::class.java)

    test("discovers typed resolver classes and factory methods without a web application") {
        runner.run { context ->
            val stripe = context.getBean(StripeAccounts::class.java)
            val merchant = context.getBean(MerchantResolver::class.java)
            val others = context.getBean(OtherResolvers::class.java)
            runBlocking {
                val result = stripe.withAccount(MerchantId(42)) { "ok" }
                stripe.withAccount("store") { }
                stripe.withAccount(AccountId("acct_direct")) { }
                assertSoftly {
                    result shouldBe "ok"
                    merchant.lookups shouldBe listOf(MerchantId(42))
                    others.lookups shouldBe listOf("store")
                }
            }
        }
    }

    test("missing mappings fail before the block runs") {
        runner.run { context ->
            val stripe = context.getBean(StripeAccounts::class.java)
            runBlocking {
                shouldThrow<NoSuchBeanDefinitionException> {
                    stripe.withAccount(42L) { error("Unexpected execution") }
                }
            }
        }
    }

    test("Spring can select a primary resolver for a shared identifier type") {
        runner.withUserConfiguration(Preferred::class.java).run { context ->
            val stripe = context.getBean(StripeAccounts::class.java)
            runBlocking { stripe.withAccount(MerchantId(1)) { } }
            context.getBean(MerchantResolver::class.java).lookups shouldBe emptyList()
        }
    }

    test("ambiguous mappings require a choice and explicit selection bypasses discovery") {
        runner.withUserConfiguration(Alternative::class.java).run { context ->
            val stripe = context.getBean(StripeAccounts::class.java)
            runBlocking {
                shouldThrow<NoUniqueBeanDefinitionException> {
                    stripe.withAccount(MerchantId(1)) { error("Unexpected execution") }
                }
                val resolver = context.getBean(MerchantResolver::class.java)
                stripe.withAccount(MerchantId(2), resolver) { }
                resolver.lookups shouldBe listOf(MerchantId(2))
            }
        }
    }
}) {
    @JvmInline
    value class MerchantId(val id: Int)

    class MerchantResolver : ConnectedAccountResolver<MerchantId> {
        val lookups = mutableListOf<MerchantId>()

        override suspend fun resolve(source: MerchantId): AccountId {
            lookups.add(source)
            return AccountId("acct_${source.id}")
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OtherResolvers {
        val lookups = mutableListOf<String>()

        @Bean
        fun storeResolver() = ConnectedAccountResolver<String> {
            lookups.add(it)
            AccountId("acct_$it")
        }
    }

    @Configuration(proxyBeanMethods = false)
    class Preferred {
        @Bean
        @Primary
        fun preferred() = ConnectedAccountResolver<MerchantId> { AccountId("acct_preferred") }
    }

    @Configuration(proxyBeanMethods = false)
    class Alternative {
        @Bean
        fun alternative() = ConnectedAccountResolver<MerchantId> { AccountId("acct_other") }
    }
}
