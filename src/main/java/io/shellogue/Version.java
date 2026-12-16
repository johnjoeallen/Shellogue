package io.shellogue;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Component;

/**
 * What build this server is. In a deployment it is the version Ignition gave the build (the {@code VERSION}
 * build arg, kept by the Dockerfile as {@code APP_VERSION}: 1.2.3 for a release, main-&lt;sha&gt; for a dev
 * deploy, pr-&lt;n&gt; for a preview). Without it (a local run) it is the Maven version plus the build time,
 * or "dev" with no build information. Either way it changes with each build, so a page loaded from an
 * older one can tell it is out of date.
 */
@Component
public class Version {
    private final String value;

    public Version(ObjectProvider<BuildProperties> build, @Value("${APP_VERSION:}") String assigned) {
        BuildProperties b = build.getIfAvailable();
        if (assigned != null && !assigned.isBlank()) this.value = assigned.strip();
        else this.value = b == null ? "dev" : b.getVersion() + "+" + (b.getTime() == null ? "0" : Long.toString(b.getTime().toEpochMilli(), 36));
    }

    public String value() { return value; }
}
