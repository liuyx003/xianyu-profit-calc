package androidx.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Minimal stub of androidx.annotation.RestrictTo (CLASS retention marker).
 * Vendored for the same reason as NonNull/Nullable: the Shizuku API
 * classes reference it, and the annotation artifact is not downloadable
 * here. Scope values match the real androidx.annotation 1.x definition.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.ANNOTATION_TYPE, ElementType.TYPE, ElementType.METHOD,
        ElementType.CONSTRUCTOR, ElementType.FIELD, ElementType.PACKAGE})
public @interface RestrictTo {
    Scope[] value();

    enum Scope {
        LIBRARY,
        LIBRARY_GROUP,
        SUBCLASSES,
        TESTS
    }
}
