package androidx.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.annotation.ElementType;

/**
 * Minimal stub of androidx.annotation.VisibleForTesting (CLASS retention marker).
 * ML Kit classes reference it; vendored for the same reason as NonNull (see
 * that file). The otherwise element + constants match the real 1.x definition.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.FIELD,
        ElementType.TYPE})
public @interface VisibleForTesting {
    int otherwise() default NONE;
    int NONE = 0;
    int PRIVATE = 1;
    int PACKAGE_PRIVATE = 2;
    int PROTECTED = 3;
}
