package de.kallifabio.cloud.module.builtin.storage;

import org.bukkit.configuration.ConfigurationSection;

import java.io.IOException;
import java.util.Locale;

/**
 * Abschnitt {@code CloudMaster.TemplateStorage} der Hauptconfig. Die Config-API speichert Werte als Text, deshalb
 * werden Zahlen und Schalter auch aus Texten gelesen.
 */
public record StorageSettings(String type, int autoPullMinutes, S3 s3, Sftp sftp) {

    public static final String SECTION = "CloudMaster.TemplateStorage";

    public record S3(String endpoint, String region, String bucket, String prefix, String accessKey, String secretKey,
                     boolean pathStyle) {
        @Override
        public String toString() {
            return "S3[bucket=" + bucket + "]"; // nie Zugangsdaten ins Log
        }
    }

    public record Sftp(String host, int port, String username, String password, String privateKey, String path,
                       String hostKeyFingerprint, boolean insecureAcceptAnyHostKey) {
        @Override
        public String toString() {
            return "Sftp[host=" + host + ", port=" + port + "]";
        }
    }

    public static StorageSettings read(ConfigurationSection config) {
        String s3 = SECTION + ".S3.";
        String sftp = SECTION + ".Sftp.";
        String type = text(config, SECTION + ".Type").toLowerCase(Locale.ROOT);
        String region = text(config, s3 + "Region");
        return new StorageSettings(
                type.isEmpty() ? "none" : type,
                Math.max(0, number(config, SECTION + ".AutoPullMinutes", 0)),
                new S3(text(config, s3 + "Endpoint"), region.isEmpty() ? "us-east-1" : region,
                        text(config, s3 + "Bucket"), text(config, s3 + "Prefix"), text(config, s3 + "AccessKey"),
                        text(config, s3 + "SecretKey"), flag(config, s3 + "PathStyle", true)),
                new Sftp(text(config, sftp + "Host"), number(config, sftp + "Port", 22), text(config, sftp + "Username"),
                        raw(config, sftp + "Password"), text(config, sftp + "PrivateKey"), text(config, sftp + "Path"),
                        text(config, sftp + "HostKeyFingerprint"),
                        flag(config, sftp + "InsecureAcceptAnyHostKey", false)));
    }

    private static String raw(ConfigurationSection config, String key) {
        Object value = config.get(key);
        return value == null ? "" : value.toString();
    }

    private static String text(ConfigurationSection config, String key) {
        return raw(config, key).trim();
    }

    private static int number(ConfigurationSection config, String key, int fallback) {
        try {
            return Integer.parseInt(text(config, key));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean flag(ConfigurationSection config, String key, boolean fallback) {
        String value = text(config, key);
        return value.isEmpty() ? fallback : Boolean.parseBoolean(value);
    }

    public boolean enabled() {
        return !"none".equals(type);
    }

    /** Was an der Konfiguration fehlt, oder null, wenn sie benutzbar ist. */
    public String problem() {
        return switch (type) {
            case "none" -> "disabled (CloudMaster.TemplateStorage.Type is none)";
            case "s3" -> s3.bucket().isEmpty() || s3.accessKey().isEmpty() || s3.secretKey().isEmpty()
                    ? "S3.Bucket, S3.AccessKey and S3.SecretKey must be set" : null;
            case "sftp" -> {
                if (sftp.host().isEmpty() || sftp.username().isEmpty()
                        || (sftp.password().isEmpty() && sftp.privateKey().isEmpty())) {
                    yield "Sftp.Host, Sftp.Username and Sftp.Password or Sftp.PrivateKey must be set";
                }
                if (sftp.hostKeyFingerprint().isEmpty() && !sftp.insecureAcceptAnyHostKey()) {
                    yield "Sftp.HostKeyFingerprint must be set (ssh-keyscan <host> | ssh-keygen -lf -)";
                }
                yield null;
            }
            default -> "unknown Type '" + type + "' (none, s3, sftp)";
        };
    }

    /** Ziel ohne Zugangsdaten; dient auch dazu, den gemerkten Stand beim Zielwechsel zu verwerfen. */
    public String target() {
        return switch (type) {
            case "s3" -> "s3 " + (s3.endpoint().isEmpty() ? "aws:" + s3.region()
                    : s3.endpoint().replaceAll("//[^/@]*@", "//")) + " " + s3.bucket() + "/" + s3.prefix();
            case "sftp" -> "sftp " + sftp.host() + ":" + sftp.port() + " " + sftp.path();
            default -> "none";
        };
    }

    public RemoteStore open() throws IOException {
        String problem = problem();
        if (problem != null) {
            throw new IOException(problem);
        }
        return "s3".equals(type) ? new S3Store(s3) : new SftpStore(sftp);
    }
}
