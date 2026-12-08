package fr.xelians.xdh.studio.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A method of a worker that no execution under the harness runs, and why.
 * <p>
 * The audit of datahub-studio-maven-plugin asks that every line of a worker is run under the
 * harness of datahub-studio-worker-test: what is not run there is not watched. A method declared
 * here is left out of that count, and named with its reason in the build log and in the
 * attestation of the jar, for the one who signs it.
 * </p>
 * <p>
 * The declaration is checked: the audit fails when a declared method is run under the harness
 * (it is watched, the declaration is false or outdated), when the reason is blank, and with the
 * checks of each {@link Kind}. A build accepts only the kinds of {@code xdh.audit.unwatched}
 * ({@link Kind#NEVER_CALLED} by default).
 * </p>
 *
 * <pre>{@code
 * @Unwatched(kind = Unwatched.Kind.NEVER_CALLED, reason = "HttpClient checks the server through SSLEngine only")
 * public void checkServerTrusted(X509Certificate[] chain, String authType) { }
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Unwatched {

    /** Why the method is not run under the harness. */
    Kind kind();

    /** Why, in words, for the reviewer who signs the attestation. Never blank. */
    String reason();

    enum Kind {
        /**
         * Required by a type the worker extends or implements, and called neither by the platform
         * nor by the JDK, such as the methods of an {@code X509ExtendedTrustManager} an
         * {@code HttpClient} never calls. Checked: the method overrides a method of a supertype;
         * otherwise it is dead code, to delete.
         */
        NEVER_CALLED,

        /**
         * May run on the platform, but no test can bring it about: an interruption at the stop of
         * the platform, a full disk. Code that may run unwatched: a build accepts it only when
         * {@code xdh.audit.unwatched} names it.
         */
        NOT_REPRODUCIBLE
    }
}
