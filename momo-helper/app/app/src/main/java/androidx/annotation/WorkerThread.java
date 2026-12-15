package androidx.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Minimal stub of androidx.annotation.WorkerThread (CLASS retention marker).
 * ML Kit classes reference it; the annotation artifact is not downloadable
 * from this build VM (Google Maven 404s androidx artifacts), so the marker
 * is vendored here to make the APK dex self-contained. Only ever used as
 * an annotation, never instantiated or reflected on.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.TYPE})
public @interface WorkerThread {
}
