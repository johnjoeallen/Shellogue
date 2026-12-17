package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ManagementSetupScriptTests {

    static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAbcdefghijklmnopqrstuvwxyz0123456789ABCDEFGH";

    @Test
    void theScriptCarriesTheAccountTheKeyAndTheHelperAndNothingUnexpanded() throws Exception {
        String s = ManagementSetupScript.render("web-1", "fleet-ops", KEY, "alice");
        assertThat(s).startsWith("#!/bin/sh").contains("ACCOUNT='fleet-ops'")
                .contains("ADMIN_KEY='" + KEY + " shellogue-admin:alice'")
                .contains("# shellogue-authkeys <account>")
                .doesNotContain("@@");
    }

    @Test
    void valuesThatCouldInjectShellAreRefused() {
        assertThatThrownBy(() -> ManagementSetupScript.render("web-1", "x'; rm -rf /; '", KEY, "alice")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagementSetupScript.render("web-1", "root", KEY, "alice")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagementSetupScript.render("web-1", "ops", KEY + "'; id; '", "alice")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagementSetupScript.render("web-1", "ops", KEY, "al'ice")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagementSetupScript.render("Web 1", "ops", KEY, "alice")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagementSetupScript.render("web-1", null, KEY, "alice")).isInstanceOf(IllegalArgumentException.class);
    }
}
