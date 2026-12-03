package io.github.dornol.idkit.validation

import io.github.dornol.idkit.nanoid.NanoIdGenerator
import jakarta.validation.Constraint
import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import jakarta.validation.Payload
import kotlin.reflect.KClass

/**
 * Jakarta Bean Validation constraint for NanoID strings.
 *
 * The value must have exactly [size] characters, each from [alphabet]. The defaults match
 * `NanoIdGenerator()` (21 characters of `A-Za-z0-9_-`); set both to mirror a customized generator.
 * NanoIDs carry no checksum, so this checks the shape only. An invalid [size] or [alphabet] fails
 * validator initialization. `null` values are treated as valid (use `@NotNull` alongside to
 * reject them).
 *
 * Applicable to `String` / `CharSequence` properties.
 *
 * ### Usage
 *
 * ```kotlin
 * data class ShareLink(
 *     @field:ValidNanoId(size = 12) val code: String,
 * )
 * ```
 *
 * @since 4.0.0
 */
@MustBeDocumented
@Constraint(validatedBy = [NanoIdValidator::class])
@Target(
    AnnotationTarget.FIELD,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.ANNOTATION_CLASS,
)
@Retention(AnnotationRetention.RUNTIME)
annotation class ValidNanoId(
    val message: String = "must be a valid NanoID",
    /** Exact number of characters; defaults to the generator's default size. */
    val size: Int = 21,
    /** Allowed characters; defaults to [NanoIdGenerator.DEFAULT_ALPHABET]. */
    val alphabet: String = NanoIdGenerator.DEFAULT_ALPHABET,
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = [],
)

/**
 * Validator backing [ValidNanoId]. `null` is accepted (compose with `@NotNull` to reject).
 */
class NanoIdValidator : ConstraintValidator<ValidNanoId, CharSequence> {
    private var size: Int = 0
    private var alphabet: Set<Char> = emptySet()

    override fun initialize(constraintAnnotation: ValidNanoId) {
        require(constraintAnnotation.size >= 1) {
            "@ValidNanoId size must be >= 1, but was ${constraintAnnotation.size}"
        }
        require(constraintAnnotation.alphabet.length >= 2) {
            "@ValidNanoId alphabet must contain at least 2 characters, but was '${constraintAnnotation.alphabet}'"
        }
        size = constraintAnnotation.size
        alphabet = constraintAnnotation.alphabet.toSet()
    }

    override fun isValid(value: CharSequence?, context: ConstraintValidatorContext?): Boolean =
        value == null || (value.length == size && value.all { it in alphabet })
}
