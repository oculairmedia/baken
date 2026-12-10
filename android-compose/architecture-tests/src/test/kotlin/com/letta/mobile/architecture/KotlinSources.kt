package com.letta.mobile.architecture

import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * One Kotlin source file as the Kotlin compiler's own parser reads it, with nothing resolved: its package, its imports,
 * and every class, interface, object (named, companion or anonymous) and type alias declared in it.
 *
 * Supertype and type-alias targets are simple names. A name the file imports under an alias reads as the name it
 * imports, so `import a.NodeCarrier as Carrier` then `class X : Carrier` reads as `NodeCarrier`; backticks never count.
 */
internal class KotlinSource(
    val packageName: String,
    val imports: List<KotlinImport>,
    val declarations: List<KotlinDeclaration>,
    val typeAliases: List<KotlinTypeAlias>,
)

/** One import: the qualified name it names (the package for a star import, when [allUnder]). */
internal class KotlinImport(val name: String, val allUnder: Boolean)

/** One class, interface or object and the simple names of its direct supertypes. An object expression has no [name]. */
internal class KotlinDeclaration(val name: String, val isInterface: Boolean, val supertypes: List<String>)

/** `typealias [name] = [target]<...>`, by simple names. */
internal class KotlinTypeAlias(val name: String, val target: String)

internal object KotlinSources {
    /** The compiler's PSI parser. Only the parser is used: no module, classpath or resolution. */
    private val psi: KtPsiFactory by lazy {
        val configuration = CompilerConfiguration().apply {
            put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
        }
        val environment = KotlinCoreEnvironment.createForProduction(
            Disposer.newDisposable(),
            configuration,
            EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
        KtPsiFactory(environment.project, markGenerated = false)
    }

    /** Parses [text]. The parser recovers from any syntax it does not know, so a file never fails to read. */
    fun read(text: String, fileName: String = "Source.kt"): KotlinSource = psi.createFile(fileName, text).toSource()
}

private fun KtFile.toSource(): KotlinSource {
    val aliases = importDirectives.mapNotNull { directive ->
        val alias = directive.aliasName ?: return@mapNotNull null
        directive.importedFqName?.let { alias to it.shortName().asString() }
    }.toMap()

    fun KtTypeReference.simpleName(): String? {
        val type = typeElement as? KtUserType ?: return null
        val name = type.referencedName ?: return null
        return if (type.qualifier == null) aliases[name] ?: name else name
    }

    return KotlinSource(
        packageName = packageFqName.asString(),
        imports = importDirectives.mapNotNull { directive ->
            directive.importedFqName?.let { KotlinImport(it.asString(), directive.isAllUnder) }
        },
        declarations = collectDescendantsOfType<KtClassOrObject>().map { declaration ->
            KotlinDeclaration(
                name = declaration.name.orEmpty(),
                isInterface = (declaration as? KtClass)?.isInterface() == true,
                supertypes = declaration.superTypeListEntries.mapNotNull { it.typeReference?.simpleName() },
            )
        },
        typeAliases = collectDescendantsOfType<KtTypeAlias>().mapNotNull { alias ->
            val name = alias.name ?: return@mapNotNull null
            alias.getTypeReference()?.simpleName()?.let { KotlinTypeAlias(name, it) }
        },
    )
}
