package androidx.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Minimal stub of androidx.annotation.NonNull (CLASS retention marker).
 * The Shizuku API classes reference it in annotations; Maven Central /
 * Google Maven are unreachable from this build VM, so the marker is
 * vendored here to make the APK dex self-contained. It is only ever
 * used as an annotation, never instantiated or reflected on.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.PARAMETER, ElementType.FIELD,
        ElementType.LOCAL_VARIABLE, ElementType.ANNOTATION_TYPE,
        ElementType.PACKAGE, ElementType.TYPE_USE})
public @interface NonNull {
}
