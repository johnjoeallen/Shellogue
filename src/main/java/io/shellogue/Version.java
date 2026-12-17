package io.shellogue;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Component;

/**
 * What build this server is. In a deployment it is the version Ignition gave the build (the {@code VERSION}
 * build arg, kept by the Dockerfile as {@code APP_VERSION}: 1.2.3 for a release, main-&lt;sha&gt; for a dev
 * deploy, pr-&lt;n&gt; for a preview). A preview keeps the same number across pushes, so the commit's short sha is
 * added (pr-&lt;n&gt;-&lt;sha&gt;): without it a page could never tell that the preview had been rebuilt. Without it (a local run) it is the Maven version plus the build time,
 * or "dev" with no build information. Either way it changes with each build, so a page loaded from an
 * older one can tell it is out of date.
 */
@Component
public class Version {
    private final String value;

    public Version(ObjectProvider<BuildProperties> build, String assigned) { this(build, assigned, ""); }

    @Autowired
    public Version(ObjectProvider<BuildProperties> build, @Value("${APP_VERSION:}") String assigned, @Value("${APP_GIT_SHA:}") String sha) {
        BuildProperties b = build.getIfAvailable();
        if (assigned != null && !assigned.isBlank()) {
            String v = assigned.strip();
            String s = sha == null ? "" : sha.strip();
            this.value = v.startsWith("pr-") && s.length() >= 7 ? v + "-" + s.substring(0, 7) : v;
        }
        else this.value = b == null ? "dev" : b.getVersion() + "+" + (b.getTime() == null ? "0" : Long.toString(b.getTime().toEpochMilli(), 36));
    }

    public String value() { return value; }
}
