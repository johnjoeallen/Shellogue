package io.shellogue;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.info.BuildProperties;

import java.util.Properties;

class VersionTests {
    private static org.springframework.beans.factory.ObjectProvider<BuildProperties> provider(BuildProperties b) {
        var f = new StaticListableBeanFactory();
        if (b != null) f.addBean("build", b);
        return f.getBeanProvider(BuildProperties.class);
    }

    @Test
    void assignedVersionWins() {
        assertThat(new Version(provider(null), " 1.2.3 ").value()).isEqualTo("1.2.3");
    }

    @Test
    void fallsBackToBuildInfoThenDev() {
        var p = new Properties();
        p.setProperty("version", "0.1.0-SNAPSHOT");
        p.setProperty("time", "2026-12-16T17:00:00Z");
        assertThat(new Version(provider(new BuildProperties(p)), "").value()).startsWith("0.1.0-SNAPSHOT+");
        assertThat(new Version(provider(null), "").value()).isEqualTo("dev");
    }
}
