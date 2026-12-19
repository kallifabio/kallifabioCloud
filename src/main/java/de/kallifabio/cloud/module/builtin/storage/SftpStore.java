package de.kallifabio.cloud.module.builtin.storage;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.UserInfo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** SFTP-Speicher (JSch). Ohne passenden Host-Key-Fingerabdruck wird vor der Anmeldung abgebrochen. */
final class SftpStore implements RemoteStore {

    private final String base;
    private Session session;
    private ChannelSftp sftp;

    SftpStore(StorageSettings.Sftp settings) throws IOException {
        String path = settings.path().isEmpty() ? "." : settings.path().replaceAll("(?<=.)/+$", "");
        if (path.matches(".*[*?\\\\].*")) {
            throw new IOException("Sftp.Path must not contain * ? or \\");
        }
        this.base = path;
        FingerprintCheck hostKeys = new FingerprintCheck(settings.hostKeyFingerprint(), settings.insecureAcceptAnyHostKey());
        try {
            JSch jsch = new JSch();
            jsch.setHostKeyRepository(hostKeys);
            boolean useKey = !settings.privateKey().isEmpty();
            if (useKey) {
                // Mit PrivateKey ist Password nur die Passphrase des Schluessels und geht nie an den Server.
                byte[] passphrase = settings.password().isEmpty() ? null
                        : settings.password().getBytes(StandardCharsets.UTF_8);
                if (settings.privateKey().startsWith("-----BEGIN")) {
                    jsch.addIdentity("template-storage", settings.privateKey().getBytes(StandardCharsets.UTF_8), null,
                            passphrase);
                } else {
                    jsch.addIdentity(settings.privateKey(), passphrase);
                }
            }
            session = jsch.getSession(settings.username(), settings.host(), settings.port());
            if (!useKey) {
                session.setPassword(settings.password());
            }
            session.setConfig("StrictHostKeyChecking", "yes");
            session.setConfig("PreferredAuthentications", useKey ? "publickey" : "password,keyboard-interactive");
            session.setDaemonThread(true);
            session.setServerAliveInterval(15_000);
            session.setServerAliveCountMax(4);
            session.connect(15_000);
            sftp = (ChannelSftp) session.openChannel("sftp");
            sftp.connect(15_000);
        } catch (JSchException e) {
            close();
            if (hostKeys.rejected != null) {
                throw new IOException("SFTP host key mismatch: server offered " + hostKeys.rejected
                        + " which is not in Sftp.HostKeyFingerprint", e);
            }
            throw new IOException("SFTP connection failed: " + e.getMessage(), e);
        }
    }

    private String full(String key) {
        return base.endsWith("/") ? base + key : base + "/" + key;
    }

    private static IOException failure(String what, SftpException e) {
        return new IOException("SFTP " + what + " failed: " + e.getMessage(), e);
    }

    @Override
    public List<String> listTemplates() throws IOException {
        List<String> directories = new ArrayList<>();
        try {
            for (ChannelSftp.LsEntry entry : sftp.ls(base)) {
                String name = entry.getFilename();
                if (entry.getAttrs().isDir() && !name.equals(".") && !name.equals("..") && !name.matches(".*[*?\\\\].*")) {
                    directories.add(name);
                }
            }
        } catch (SftpException e) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                return List.of();
            }
            throw failure("list", e);
        }
        List<String> names = new ArrayList<>();
        for (String name : directories) {
            if (exists(name + "/manifest.json")) {
                names.add(name);
            }
        }
        return names;
    }

    @Override
    public boolean exists(String key) throws IOException {
        try {
            sftp.stat(full(key));
            return true;
        } catch (SftpException e) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                return false;
            }
            throw failure("stat " + key, e);
        }
    }

    @Override
    public Optional<byte[]> read(String key, int maxBytes) throws IOException {
        if (!exists(key)) {
            return Optional.empty();
        }
        try {
            if (sftp.stat(full(key)).getSize() > maxBytes) {
                throw new IOException("SFTP file " + key + " is too large");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            sftp.get(full(key), out);
            return Optional.of(out.toByteArray());
        } catch (SftpException e) {
            throw failure("get " + key, e);
        }
    }

    @Override
    public void download(String key, Path target) throws IOException {
        try (OutputStream out = Files.newOutputStream(target)) {
            sftp.get(full(key), out);
        } catch (SftpException e) {
            throw failure("get " + key, e);
        }
    }

    @Override
    public void upload(String key, Path source) throws IOException {
        String target = full(key);
        String partial = target + ".part-" + UUID.randomUUID();
        try {
            makeParents(target);
            try (InputStream in = Files.newInputStream(source)) {
                sftp.put(in, partial);
            }
            try {
                sftp.rename(partial, target);
            } catch (SftpException exists) {
                // Server ohne posix-rename koennen nicht ueber eine vorhandene Datei umbenennen.
                sftp.rm(target);
                sftp.rename(partial, target);
            }
        } catch (SftpException e) {
            try {
                sftp.rm(partial);
            } catch (SftpException ignored) {
                // die Teildatei gab es noch nicht
            }
            throw failure("put " + key, e);
        }
    }

    private void makeParents(String file) throws SftpException {
        int slash = file.indexOf('/', 1);
        while (slash > 0) {
            String directory = file.substring(0, slash);
            if (!directory.equals(".")) {
                try {
                    sftp.stat(directory);
                } catch (SftpException missing) {
                    if (missing.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                        throw missing;
                    }
                    sftp.mkdir(directory);
                }
            }
            slash = file.indexOf('/', slash + 1);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        try {
            sftp.rm(full(key));
        } catch (SftpException e) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                throw failure("delete " + key, e);
            }
        }
    }

    @Override
    public void close() {
        if (sftp != null) {
            sftp.disconnect();
        }
        if (session != null) {
            session.disconnect();
        }
    }

    /** Vergleicht den Schluessel des Servers mit dem Fingerabdruck im Format von {@code ssh-keygen -lf}. */
    private static final class FingerprintCheck implements HostKeyRepository {
        private final Set<String> accepted;
        private final boolean acceptAny;
        private volatile String rejected;

        FingerprintCheck(String configured, boolean insecureAcceptAny) {
            this.accepted = Arrays.stream(configured.split("[,\\s]+"))
                    .map(value -> value.replaceFirst("(?i)^SHA256:", "").replaceAll("=+$", ""))
                    .filter(value -> !value.isEmpty())
                    .collect(Collectors.toSet());
            // Ein gesetzter Fingerabdruck wird auch dann geprueft, wenn der Opt-out an ist.
            this.acceptAny = insecureAcceptAny && accepted.isEmpty();
        }

        @Override
        public int check(String host, byte[] key) {
            try {
                String fingerprint = Base64.getEncoder().withoutPadding()
                        .encodeToString(MessageDigest.getInstance("SHA-256").digest(key));
                if (acceptAny || accepted.contains(fingerprint)) {
                    return OK;
                }
                rejected = type(key) + " SHA256:" + fingerprint;
                return NOT_INCLUDED;
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        private static String type(byte[] key) {
            int length = key.length < 4 ? 0 : ByteBuffer.wrap(key).getInt();
            return length > 0 && length <= 64 && key.length >= 4 + length
                    ? new String(key, 4, length, StandardCharsets.US_ASCII) : "unknown";
        }

        @Override
        public void add(HostKey hostkey, UserInfo ui) {
        }

        @Override
        public void remove(String host, String type) {
        }

        @Override
        public void remove(String host, String type, byte[] key) {
        }

        @Override
        public String getKnownHostsRepositoryID() {
            return "template-storage-fingerprint";
        }

        @Override
        public HostKey[] getHostKey() {
            return new HostKey[0];
        }

        @Override
        public HostKey[] getHostKey(String host, String type) {
            return new HostKey[0];
        }
    }
}
