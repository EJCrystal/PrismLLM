package dev.soven.prismllm.quota.domain

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * 配额模块的依赖边界：策略与内存限流器只允许 JDK、Kotlin 标准库、协程原语与共享 IP 网段值对象；
 * 应用服务可以依赖共享内核的错误类型；持久化可再加 Exposed 与 JSON 序列化，
 * 但都不感知渠道、路由或 HTTP 框架。
 *
 * 额度策略不感知渠道、路由、持久化或 HTTP；一旦引入这些依赖，
 * 「请求是否放行」的判定就会与运行时基础设施重新耦合。
 *
 * @author 文杰
 * @since 2026-11-09
 */
class QuotaArchitectureTest {
    private val classes: JavaClasses = ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages(
            "dev.soven.prismllm.quota.domain",
            "dev.soven.prismllm.quota.infra",
            "dev.soven.prismllm.quota.persistence",
        )

    private val quotaDomainDependencies = arrayOf(
        "java..",
        "kotlin..",
        "kotlinx.coroutines..",
        "org.jetbrains.annotations..",
        "dev.soven.prismllm.quota.domain..",
        "dev.soven.prismllm.shared.net..",
        "dev.soven.prismllm.shared.domain..",
    )

    private val quotaInfraDependencies = arrayOf(
        "java..",
        "kotlin..",
        "kotlinx.coroutines..",
        "org.jetbrains.annotations..",
        "io.ktor..",
        "dev.soven.prismllm.quota.domain..",
        "dev.soven.prismllm.quota.infra..",
        "dev.soven.prismllm.shared.domain..",
        "dev.soven.prismllm.shared.error..",
    )

    /** 调用方密钥与额度账本的持久化只认识本模块领域模型、Exposed 与 JSON 序列化。 */
    private val quotaPersistenceDependencies = arrayOf(
        "java..",
        "kotlin..",
        "kotlinx.coroutines..",
        "kotlinx.serialization..",
        "org.jetbrains.annotations..",
        "org.jetbrains.exposed..",
        "dev.soven.prismllm.quota.domain..",
        "dev.soven.prismllm.shared.domain..",
        "dev.soven.prismllm.quota.persistence..",
    )

    @Test
    fun `import covers the quota module`() {
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits" },
            "ArchUnit 未导入配额模块类，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.domain.ClientKeyRecord" },
            "ArchUnit 未导入调用方密钥记录，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.infra.ClientKeyQuotaService" },
            "ArchUnit 未导入密钥额度服务，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.infra.RequestLimitService" },
            "ArchUnit 未导入请求准入服务，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.persistence.ClientKeyRepository" },
            "ArchUnit 未导入调用方密钥仓储，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.persistence.ClientKeyQuotaRepository" },
            "ArchUnit 未导入额度账本仓储，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.persistence.ClientKeys" },
            "ArchUnit 未导入调用方密钥表，规则会空跑",
        )
        assertTrue(
            classes.any { it.name == "dev.soven.prismllm.quota.persistence.ClientKeyQuotaUsages" },
            "ArchUnit 未导入额度账本表，规则会空跑",
        )
    }

    @Test
    fun `quota domain only depends on the allowlist`() {
        classes()
            .that().resideInAnyPackage("dev.soven.prismllm.quota.domain..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(*quotaDomainDependencies)
            .check(classes)
    }

    @Test
    fun `quota infra only depends on the allowlist`() {
        classes()
            .that().resideInAnyPackage("dev.soven.prismllm.quota.infra..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(*quotaInfraDependencies)
            .check(classes)
    }

    @Test
    fun `quota persistence only depends on the allowlist`() {
        classes()
            .that().resideInAnyPackage("dev.soven.prismllm.quota.persistence..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(*quotaPersistenceDependencies)
            .check(classes)
    }
}
