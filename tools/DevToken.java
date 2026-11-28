import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The development token issuer: it holds a private key and signs the RS256 tokens used in demos and tests.
 * <b>For development only</b>: whoever can read the private key can be any user of a gateway that trusts it.
 *
 * <pre>
 *   java tools/DevToken.java keys [--force]
 *   java tools/DevToken.java token --user alice --tier pro [--ttl 1h]
 * </pre>
 *
 * It needs only the JDK (11 or newer). The keys go to {@code dev-keys/} (or {@code --dir}), which git ignores.
 */
public class DevToken {

    // The gateway has to be configured with these (see infra/gateway/application.yml).
    static final String ISSUER = "rate-limiter-dev";
    static final String AUDIENCE = "gateway";
    static final String KEY_ID = "dev";

    private static final String PRIVATE_FILE = "private.pem";
    /** In a folder of its own, which is all that compose.yaml gives the gateways. */
    private static final String PUBLIC_FILE = "public/" + KEY_ID + ".pem";
    /** What a user or tier may be made of. Nothing here needs escaping in JSON. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._@:-]{1,128}");
    private static final Pattern TTL = Pattern.compile("(-?\\d{1,9})([smhd])");

    private static final String USAGE = String.join("\n",
            "Development token issuer (not for production)",
            "",
            "  java tools/DevToken.java keys [--force]",
            "      create a key pair; --force replaces one (then restart the gateways)",
            "",
            "  java tools/DevToken.java token --user <id> --tier <tier> [--ttl <time>]",
            "      print a token; <time> is like 90s, 15m, 1h (the default) or 7d.",
            "      A negative time makes an expired token: --ttl -5m",
            "",
            "  --dir <folder>   where the keys are (default: dev-keys)");

    /** A mistake in how the tool was called, as opposed to a failure inside it. */
    private static final class Usage extends RuntimeException {
        Usage(String message) {
            super(message);
        }
    }

    public static void main(String[] args) throws IOException, GeneralSecurityException {
        try {
            run(args);
        } catch (Usage e) {
            System.err.println(e.getMessage());
            System.exit(2);
        }
    }

    private static void run(String[] args) throws IOException, GeneralSecurityException {
        if (args.length == 0) {
            throw new Usage(USAGE);
        }
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--force")) {
                options.put("--force", "");
            } else if (args[i].startsWith("--") && i + 1 < args.length) {
                options.put(args[i], args[++i]);
            } else {
                throw new Usage("Unexpected argument: " + args[i] + "\n\n" + USAGE);
            }
        }
        String dir = options.remove("--dir");
        Path folder = Path.of(dir == null ? "dev-keys" : dir);

        switch (args[0]) {
            case "keys" -> {
                boolean force = options.remove("--force") != null;
                rejectOthers(options);
                createKeys(folder, force);
            }
            case "token" -> {
                String user = name(options.remove("--user"), "--user");
                String tier = name(options.remove("--tier"), "--tier");
                Duration ttl = ttl(options.remove("--ttl"));
                rejectOthers(options);
                // "\n" only: on Windows println would end the line with "\r\n", and a shell may keep the "\r"
                System.out.print(token(folder, user, tier, ttl) + "\n");
            }
            default -> throw new Usage("Unknown command: " + args[0] + "\n\n" + USAGE);
        }
    }

    private static void rejectOthers(Map<String, String> left) {
        if (!left.isEmpty()) {
            throw new Usage("Unknown option for this command: " + String.join(", ", left.keySet()) + "\n\n" + USAGE);
        }
    }

    private static String name(String value, String option) {
        if (value == null || !NAME.matcher(value).matches()) {
            throw new Usage(option + " is required: 1-128 letters, digits or . _ @ : -");
        }
        return value;
    }

    private static Duration ttl(String value) {
        if (value == null) {
            return Duration.ofHours(1);
        }
        var match = TTL.matcher(value);
        if (!match.matches()) {
            throw new Usage("--ttl must be a whole number followed by s, m, h or d, such as 15m or -5m");
        }
        long amount = Long.parseLong(match.group(1));
        return switch (match.group(2)) {
            case "s" -> Duration.ofSeconds(amount);
            case "m" -> Duration.ofMinutes(amount);
            case "h" -> Duration.ofHours(amount);
            default -> Duration.ofDays(amount);
        };
    }

    private static void createKeys(Path folder, boolean force) throws IOException, GeneralSecurityException {
        Path privateFile = folder.resolve(PRIVATE_FILE);
        Path publicFile = folder.resolve(PUBLIC_FILE);
        if (!force && (Files.exists(privateFile) || Files.exists(publicFile))) {
            throw new Usage("There are keys in " + folder + " already. Replacing them (--force) makes every token "
                    + "signed with them invalid.");
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();

        Files.createDirectories(publicFile.getParent());
        Files.deleteIfExists(privateFile);
        Files.createFile(privateFile);
        // before the key is in it; Windows has no such permissions and keeps those of the folder
        if (privateFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(privateFile, PosixFilePermissions.fromString("rw-------"));
        }
        Files.writeString(privateFile, pem("PRIVATE KEY", pair.getPrivate().getEncoded()));
        // written over, not recreated, so that a container with this file mounted sees the new key
        Files.writeString(publicFile, pem("PUBLIC KEY", pair.getPublic().getEncoded()));
        System.err.println("Created " + privateFile + " (keep it to yourself) and " + publicFile + ".");
    }

    private static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    private static PrivateKey privateKey(Path folder) throws IOException, GeneralSecurityException {
        Path file = folder.resolve(PRIVATE_FILE);
        if (!Files.isRegularFile(file)) {
            throw new Usage("No private key at " + file + ". Create one first: java tools/DevToken.java keys");
        }
        String base64 = Files.readString(file).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
    }

    private static String token(Path folder, String user, String tier, Duration ttl)
            throws IOException, GeneralSecurityException {
        PrivateKey key = privateKey(folder);
        long now = Instant.now().getEpochSecond();
        long expires = now + ttl.toSeconds();
        // an expired token was issued before it expired
        long issued = Math.min(now, expires - 60);

        String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + KEY_ID + "\"}";
        String claims = "{\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"sub\":\"" + user
                + "\",\"tier\":\"" + tier + "\",\"iat\":" + issued + ",\"exp\":" + expires + "}";
        String signed = encode(header.getBytes(StandardCharsets.UTF_8)) + "."
                + encode(claims.getBytes(StandardCharsets.UTF_8));

        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(signed.getBytes(StandardCharsets.US_ASCII));
        return signed + "." + encode(signature.sign());
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
