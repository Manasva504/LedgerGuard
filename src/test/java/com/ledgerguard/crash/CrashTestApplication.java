package com.ledgerguard.crash;

import com.ledgerguard.LedgerGuardApplication;
import com.ledgerguard.payments.PaymentCheckpoints;
import com.ledgerguard.payments.PaymentCheckpoints.Checkpoint;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

/**
 * The real application, started by the crash tests in a separate JVM ({@link AppProcess}). It differs from
 * production in two ways only:
 * <ul>
 *   <li>with {@code --ledgerguard.crash.pause-at=<CHECKPOINT>}, the first payment that reaches that
 *       checkpoint writes the marker file {@code --ledgerguard.crash.marker-file} and then blocks forever,
 *       holding its transaction open, until the test kills the process;</li>
 *   <li>component scanning skips {@code @TestConfiguration} classes, which are on this JVM's classpath
 *       (it is the test classpath) but belong to the in-process tests.</li>
 * </ul>
 */
public final class CrashTestApplication {

    private CrashTestApplication() {
    }

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(LedgerGuardApplication.class);
        app.addInitializers(context -> {
            var beans = context.getBeanFactory();
            beans.registerSingleton("crashTestExcludeTestConfigurations", new ExcludeTestConfigurations());
            String pauseAt = context.getEnvironment().getProperty("ledgerguard.crash.pause-at");
            if (pauseAt != null && !pauseAt.isBlank()) {
                Path marker = Path.of(context.getEnvironment().getRequiredProperty("ledgerguard.crash.marker-file"));
                beans.registerSingleton("crashTestCheckpoints",
                        new PausingCheckpoints(Checkpoint.valueOf(pauseAt), marker));
            }
        });
        app.run(args);
    }

    /** Pauses the first payment that reaches {@code pauseAt}, forever. */
    static final class PausingCheckpoints implements PaymentCheckpoints {

        private final Checkpoint pauseAt;
        private final Path marker;

        PausingCheckpoints(Checkpoint pauseAt, Path marker) {
            this.pauseAt = pauseAt;
            this.marker = marker;
        }

        @Override
        public void reached(Checkpoint checkpoint) {
            if (checkpoint != pauseAt) {
                return;
            }
            System.out.println("CRASH-TEST: paused at " + checkpoint + " on thread " + Thread.currentThread().getName());
            try {
                // Write then rename, so the test never sees a half-written marker.
                Path tmp = marker.resolveSibling(marker.getFileName() + ".tmp");
                Files.writeString(tmp, checkpoint.name());
                Files.move(tmp, marker, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            while (true) {  // until the test kills this process
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    // Keep holding the transaction: only the kill may end this.
                }
            }
        }
    }

    /** Keeps the in-process tests' {@code @TestConfiguration} classes (such as the Testcontainers one) out. */
    static final class ExcludeTestConfigurations extends TypeExcludeFilter {

        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
            return reader.getAnnotationMetadata().hasAnnotation(TestConfiguration.class.getName());
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ExcludeTestConfigurations;
        }

        @Override
        public int hashCode() {
            return ExcludeTestConfigurations.class.hashCode();
        }
    }
}
