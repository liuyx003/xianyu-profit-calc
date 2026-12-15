package androidx.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.annotation.ElementType;

/**
 * Minimal stub of androidx.annotation.RequiresApi (CLASS retention marker).
 * ML Kit classes reference it; vendored for the same reason as NonNull (see
 * that file).
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR,
        ElementType.FIELD})
public @interface RequiresApi {
    int value() default 1;
    int api() default 1;
}
