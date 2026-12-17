package io.shellogue.ssh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;

/**
 * Builds the one-off script an operator runs, as root, on a target host to enable its management account.
 * Every value placed in the script is validated first, because the result is a shell script run as root.
 */
public final class ManagementSetupScript {

    private static final Pattern HOST = Pattern.compile("^[a-z0-9][a-z0-9-]{0,38}$");
    private static final Pattern TAG = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern KEY = Pattern.compile("^ssh-ed25519 [A-Za-z0-9+/=]{1,200}$");

    private ManagementSetupScript() { }

    /** The script, for a host's management account and the administrator's public key ("ssh-ed25519 AAAA…"). */
    public static String render(String hostName, String account, String adminPublicKey, String adminUsername) throws IOException {
        if (hostName == null || !HOST.matcher(hostName).matches()) throw new IllegalArgumentException("Invalid host name.");
        if (account == null) throw new IllegalArgumentException("This host has no management account.");
        HostService.validateAccount(account);
        if (adminUsername == null || !TAG.matcher(adminUsername).matches()) throw new IllegalArgumentException("Invalid administrator name.");
        if (adminPublicKey == null || !KEY.matcher(adminPublicKey.strip()).matches()) throw new IllegalArgumentException("Invalid administrator key.");

        String helper = text("provisioner/shellogue-authkeys");
        String template = text("provisioner/enable-management.sh.tmpl");
        // The helper goes in last, so nothing in it is ever treated as a placeholder.
        return template
                .replace("@@HOST@@", hostName)
                .replace("@@ACCOUNT@@", account)
                .replace("@@ADMIN_TAG@@", adminUsername)
                .replace("@@ADMIN_KEY@@", adminPublicKey.strip() + " shellogue-admin:" + adminUsername)
                .replace("@@HELPER_SCRIPT@@", helper.stripTrailing());
    }

    public static String fileName(String hostName) { return "shellogue-enable-management-" + hostName + ".sh"; }

    private static String text(String path) throws IOException {
        return new String(new ClassPathResource(path).getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
