package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class EgressPolicyTests {

    private final EgressPolicy strict = new EgressPolicy(false);

    @Test
    void refusesLoopbackLinkLocalMetadataAndUnspecified() {
        for (String target : new String[] {"127.0.0.1", "localhost", "169.254.169.254", "169.254.1.1", "0.0.0.0", "::1", "fe80::1", "fd00:ec2::254", "224.0.0.1"}) {
            assertThatThrownBy(() -> strict.resolve(target)).as(target).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void allowsPrivateAndPublicAddresses() {
        assertThat(strict.resolve("10.1.2.3").getHostAddress()).isEqualTo("10.1.2.3");
        assertThat(strict.resolve("192.168.1.10").getHostAddress()).isEqualTo("192.168.1.10");
        assertThat(strict.resolve("93.184.216.34").getHostAddress()).isEqualTo("93.184.216.34");
    }

    @Test
    void loopbackCanBeAllowedForDevelopmentButMetadataNever() {
        var dev = new EgressPolicy(true);
        assertThat(dev.resolve("127.0.0.1")).isNotNull();
        assertThatThrownBy(() -> dev.resolve("169.254.169.254")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validationRejectsRootAndOddNames() {
        assertThatThrownBy(() -> HostService.validate("web", "h.example", 22, "root")).hasMessageContaining("root");
        assertThatThrownBy(() -> HostService.validate("Web Server", "h.example", 22, "bob")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostService.validate("web", "h.example; rm -rf /", 22, "bob")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostService.validate("web", "h.example", 0, "bob")).isInstanceOf(IllegalArgumentException.class);
        HostService.validate("web-1", "10.0.0.5", 2222, "deploy");
    }
}
