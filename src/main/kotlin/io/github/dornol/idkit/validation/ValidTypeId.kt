package io.github.dornol.idkit.validation

import io.github.dornol.idkit.typeid.TypeIdParser
import jakarta.validation.Constraint
import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import jakarta.validation.Payload
import kotlin.reflect.KClass

/**
 * Jakarta Bean Validation constraint for [TypeID](https://github.com/jetify-com/typeid) strings.
 *
 * Delegates the format check to [TypeIdParser.isValid] (spec v0.3: lowercase prefix, lowercase
 * suffix). With [prefixes] set, the TypeID must also carry one of them; list `""` to allow a
 * TypeID without a prefix. An invalid entry in [prefixes] fails validator initialization.
 * `null` values are treated as valid (use `@NotNull` alongside to reject them).
 *
 * Applicable to `String` / `CharSequence` properties.
 *
 * ### Usage
 *
 * ```kotlin
 * data class InviteRequest(
 *     @field:ValidTypeId(prefixes = ["user"]) val inviteeId: String,
 * )
 * ```
 *
 * @since 4.0.0
 */
@MustBeDocumented
@Constraint(validatedBy = [TypeIdValidator::class])
@Target(
    AnnotationTarget.FIELD,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.ANNOTATION_CLASS,
)
@Retention(AnnotationRetention.RUNTIME)
annotation class ValidTypeId(
    val message: String = "must be a valid TypeID",
    /** Allowed prefixes; empty allows any valid prefix. */
    val prefixes: Array<String> = [],
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = [],
)

/**
 * Validator backing [ValidTypeId]. `null` is accepted (compose with `@NotNull` to reject).
 */
class TypeIdValidator : ConstraintValidator<ValidTypeId, CharSequence> {
    private var prefixes: Set<String> = emptySet()

    override fun initialize(constraintAnnotation: ValidTypeId) {
        constraintAnnotation.prefixes.forEach { prefix ->
            require(TypeIdParser.isValidPrefix(prefix)) {
                "@ValidTypeId prefixes contains '$prefix', which is not a valid TypeID prefix"
            }
        }
        prefixes = constraintAnnotation.prefixes.toSet()
    }

    override fun isValid(value: CharSequence?, context: ConstraintValidatorContext?): Boolean {
        if (value == null) return true
        val typeId = value.toString()
        if (!TypeIdParser.isValid(typeId)) return false
        return prefixes.isEmpty() || TypeIdParser.prefixOf(typeId) in prefixes
    }
}
