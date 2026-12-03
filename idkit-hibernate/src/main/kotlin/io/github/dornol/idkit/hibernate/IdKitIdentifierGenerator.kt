package io.github.dornol.idkit.hibernate

import io.github.dornol.idkit.IdGenerator
import org.hibernate.MappingException
import org.hibernate.engine.config.spi.ConfigurationService
import org.hibernate.engine.spi.SharedSessionContractImplementor
import org.hibernate.generator.AnnotationBasedGenerator
import org.hibernate.generator.BeforeExecutionGenerator
import org.hibernate.generator.EventType
import org.hibernate.generator.EventTypeSets
import org.hibernate.generator.GeneratorCreationContext
import org.hibernate.id.IdentifierGenerationException
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.util.EnumSet

/**
 * Hibernate [BeforeExecutionGenerator] behind [IdKitGenerated]. Not meant to be used directly.
 *
 * Hibernate creates one instance per annotated identifier (through the bean container when one is
 * configured, e.g. Spring's) and then calls [initialize]. The generator is resolved there, so a
 * missing or mistyped generator fails while the `SessionFactory` starts rather than on first use.
 *
 * Uses the public no-argument constructor plus [AnnotationBasedGenerator.initialize], the one
 * initialization path shared by Hibernate 6.6 and 7.x.
 *
 * @since 4.0.0
 */
class IdKitIdentifierGenerator : BeforeExecutionGenerator, AnnotationBasedGenerator<IdKitGenerated> {

    private lateinit var generator: IdGenerator<*>
    private lateinit var idType: Class<*>
    private lateinit var description: String

    /**
     * Called by Hibernate once per annotated identifier. Hibernate 7.3+ deprecates this overload
     * in favor of `initialize(annotation, context)`, whose default implementation still delegates
     * here, so this single override serves every supported version.
     */
    override fun initialize(annotation: IdKitGenerated, member: Member, context: GeneratorCreationContext) {
        description = "${member.declaringClass.name}.${member.name}"
        idType = boxed(memberType(member))
        val settings = context.serviceRegistry.getService(ConfigurationService::class.java)?.settings.orEmpty()
        generator = resolve(annotation.value, settings)
        val emitted = emittedType(generator.javaClass)
        if (emitted != null && !idType.isAssignableFrom(emitted)) {
            throw MappingException(
                "@IdKitGenerated on $description: generator ${generatorLabel(annotation.value)} " +
                        "(${generator.javaClass.name}) emits ${emitted.name}, but the identifier is ${idType.name}",
            )
        }
    }

    override fun generate(
        session: SharedSessionContractImplementor,
        owner: Any?,
        currentValue: Any?,
        eventType: EventType,
    ): Any {
        val id = try {
            generator.nextId()
        } catch (failure: RuntimeException) {
            throw IdentifierGenerationException("idkit generator failed to produce an identifier for $description", failure)
        } ?: throw IdentifierGenerationException("idkit generator returned null for $description")
        if (!idType.isInstance(id)) {
            throw IdentifierGenerationException(
                "idkit generator (${generator.javaClass.name}) produced a ${id.javaClass.name} for $description, " +
                        "whose identifier type is ${idType.name}",
            )
        }
        return id
    }

    override fun getEventTypes(): EnumSet<EventType> = EventTypeSets.INSERT_ONLY

    private fun resolve(name: String, settings: Map<String, Any?>): IdGenerator<*> {
        val named = namedGenerators(settings)
        if (name.isNotEmpty()) {
            return named[name] ?: throw MappingException(
                "@IdKitGenerated(\"$name\") on $description: no generator named '$name' in " +
                        "'${IdKitHibernate.GENERATORS}' (available: ${named.keys.sorted()})",
            )
        }
        when (val default = settings[IdKitHibernate.GENERATOR]) {
            is IdGenerator<*> -> return default
            null -> Unit
            else -> throw MappingException(
                "'${IdKitHibernate.GENERATOR}' must be an IdGenerator, but was ${default.javaClass.name}",
            )
        }
        return named.values.singleOrNull() ?: throw MappingException(
            "@IdKitGenerated on $description: no default generator. Set '${IdKitHibernate.GENERATOR}', " +
                    "or name one of ${named.keys.sorted()} from '${IdKitHibernate.GENERATORS}'",
        )
    }

    private fun namedGenerators(settings: Map<String, Any?>): Map<String, IdGenerator<*>> {
        val raw = settings[IdKitHibernate.GENERATORS] ?: return emptyMap()
        if (raw !is Map<*, *>) {
            throw MappingException(
                "'${IdKitHibernate.GENERATORS}' must be a Map<String, IdGenerator>, but was ${raw.javaClass.name}",
            )
        }
        return raw.entries.associate { (key, value) ->
            if (key !is String || value !is IdGenerator<*>) {
                throw MappingException(
                    "'${IdKitHibernate.GENERATORS}' must map names to IdGenerator instances; " +
                            "found $key -> ${value?.javaClass?.name}",
                )
            }
            key to value
        }
    }

    private fun generatorLabel(name: String) = if (name.isEmpty()) "(default)" else "'$name'"

    private companion object {
        fun memberType(member: Member): Class<*> = when (member) {
            is Field -> member.type
            is Method -> member.returnType
            else -> throw MappingException("@IdKitGenerated is not supported on ${member.javaClass.name} $member")
        }

        // `Long::class.java` is the primitive `long` class; `javaObjectType` is `java.lang.Long`.
        fun boxed(type: Class<*>): Class<*> = if (type.isPrimitive) {
            when (type) {
                Long::class.java -> Long::class.javaObjectType
                Int::class.java -> Int::class.javaObjectType
                Short::class.java -> Short::class.javaObjectType
                Byte::class.java -> Byte::class.javaObjectType
                else -> type
            }
        } else {
            type
        }

        /**
         * The `T` a generator class binds in `IdGenerator<T>`, when it is a concrete class in its
         * type hierarchy (e.g. `SnowflakeIdGenerator` → `Long`). Wrappers that stay generic, such
         * as `RecoveringLeasedIdGenerator<T>`, return `null`; their output is checked per insert.
         */
        fun emittedType(type: Class<*>): Class<*>? {
            var current: Class<*>? = type
            while (current != null && current != Any::class.java) {
                for (candidate in current.genericInterfaces + listOfNotNull(current.genericSuperclass)) {
                    boundIdType(candidate)?.let { return it }
                }
                for (iface in current.interfaces) {
                    if (iface != IdGenerator::class.java && IdGenerator::class.java.isAssignableFrom(iface)) {
                        emittedType(iface)?.let { return it }
                    }
                }
                current = current.superclass
            }
            return null
        }

        private fun boundIdType(type: Type): Class<*>? {
            if (type !is ParameterizedType || type.rawType != IdGenerator::class.java) return null
            return type.actualTypeArguments.single() as? Class<*>
        }
    }
}
