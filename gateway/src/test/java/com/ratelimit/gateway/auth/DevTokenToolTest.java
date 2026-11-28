package com.ratelimit.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * Runs the development token issuer ({@code tools/DevToken.java}) as its users do, and checks its tokens with
 * the gateway's own validator, set up as the Docker Compose gateways are. So the test fails if the tool and
 * {@code infra/gateway/application.yml} stop agreeing on the issuer, audience or key id.
 */
class DevTokenToolTest {

    private static final Path REPOSITORY = Path.of("..");

    @TempDir
    static Path keys;

    private record Run(int exitCode, String out, String err) {
    }

    @BeforeAll
    static void createKeys() throws Exception {
        assertThat(tool("keys", "--dir", keys.toString()).exitCode()).isZero();
    }

    private static Run tool(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                REPOSITORY.resolve("tools/DevToken.java").toString()));
        command.addAll(List.of(args));
        Path out = Files.createTempFile("devtoken", ".out");
        Path err = Files.createTempFile("devtoken", ".err");
        try {
            Process process = new ProcessBuilder(command)
                    .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("the tool did not finish");
            }
            return new Run(process.exitValue(), Files.readString(out, StandardCharsets.UTF_8).strip(),
                    Files.readString(err, StandardCharsets.UTF_8));
        } finally {
            Files.delete(out);
            Files.delete(err);
        }
    }

    private static String token(Path dir, String... more) throws Exception {
        List<String> args = new ArrayList<>(List.of("token", "--dir", dir.toString()));
        args.addAll(List.of(more));
        Run run = tool(args.toArray(String[]::new));
        assertThat(run.exitCode()).as(run.err()).isZero();
        return run.out();
    }

    /** The gateway's validator with the settings of the Compose setup, trusting the public key in {@code dir}. */
    @SuppressWarnings("unchecked")
    private static JwtValidator composeValidator(Path dir) throws IOException {
        Map<String, Object> file = new Yaml().load(Files.readString(REPOSITORY.resolve("infra/gateway/application.yml")));
        var gateway = (Map<String, Object>) file.get("gateway");
        var jwt = (Map<String, Object>) ((Map<String, Object>) gateway.get("auth")).get("jwt");
        var publicKeys = (Map<String, String>) jwt.get("public-keys");
        assertThat(publicKeys).hasSize(1);
        String kid = publicKeys.keySet().iterator().next();
        // compose.yaml mounts the folder "public" of the keys as /app/keys
        String configured = publicKeys.get(kid);
        assertThat(configured).startsWith("file:/app/keys/");
        Path publicKey = dir.resolve("public").resolve(configured.substring("file:/app/keys/".length()));
        assertThat(Files.readString(REPOSITORY.resolve("compose.yaml"))).contains("./dev-keys/public:/app/keys:ro");
        return new JwtValidator(Map.of(kid, PublicKeyLoader.load(publicKey.toUri().toString())),
                (String) jwt.get("issuer"), (String) jwt.get("audience"), Duration.ofSeconds(30), Clock.systemUTC());
    }

    @Test
    void theEmptyFolderThatDockerLeavesWithoutKeysIsNoObstacle(@TempDir Path dir) throws Exception {
        Files.createDirectory(dir.resolve("public"));

        assertThat(tool("keys", "--dir", dir.toString()).exitCode()).isZero();

        assertThat(composeValidator(dir).validate(token(dir, "--user", "alice", "--tier", "pro")).userId())
                .isEqualTo("alice");
        // only the public key is where the gateways can see it
        try (var shared = Files.list(dir.resolve("public"))) {
            assertThat(shared.map(file -> file.getFileName().toString())).containsExactly("dev.pem");
        }
        assertThat(Files.readString(dir.resolve("public/dev.pem"))).startsWith("-----BEGIN PUBLIC KEY-----");
    }

    @Test
    void theGatewayAcceptsItsTokens() throws Exception {
        String token = token(keys, "--user", "alice@example.test", "--tier", "pro");

        Identity identity = composeValidator(keys).validate(token);

        assertThat(identity.userId()).isEqualTo("alice@example.test");
        assertThat(identity.tier()).isEqualTo("pro");
    }

    @Test
    void aNegativeLifetimeMakesAnExpiredToken() throws Exception {
        String token = token(keys, "--user", "alice", "--tier", "free", "--ttl", "-5m");

        JwtValidator validator = composeValidator(keys);

        assertThatThrownBy(() -> validator.validate(token))
                .isInstanceOfSatisfying(AuthException.class,
                        e -> assertThat(e.reason()).isEqualTo(AuthException.Reason.EXPIRED));
    }

    @Test
    void keysAreReplacedOnlyWhenAskedAndOldTokensThenStopWorking(@TempDir Path dir) throws Exception {
        assertThat(tool("keys", "--dir", dir.toString()).exitCode()).isZero();
        String before = Files.readString(dir.resolve("private.pem"));
        String oldToken = token(dir, "--user", "alice", "--tier", "pro");

        Run refused = tool("keys", "--dir", dir.toString());

        assertThat(refused.exitCode()).isEqualTo(2);
        assertThat(refused.err()).contains("--force");
        assertThat(Files.readString(dir.resolve("private.pem"))).isEqualTo(before);

        assertThat(tool("keys", "--force", "--dir", dir.toString()).exitCode()).isZero();

        JwtValidator validator = composeValidator(dir);
        assertThatThrownBy(() -> validator.validate(oldToken))
                .isInstanceOfSatisfying(AuthException.class,
                        e -> assertThat(e.reason()).isEqualTo(AuthException.Reason.BAD_SIGNATURE));
        assertThat(validator.validate(token(dir, "--user", "bob", "--tier", "pro")).userId()).isEqualTo("bob");
    }

    @Test
    void mistakesPrintNoTokenAndSayWhatIsWrong(@TempDir Path empty) throws Exception {
        Run noKeys = tool("token", "--dir", empty.toString(), "--user", "alice", "--tier", "pro");
        // a quote would otherwise let a "user" add claims of its own
        Run badUser = tool("token", "--dir", keys.toString(), "--user", "a\",\"tier\":\"enterprise", "--tier", "free");
        Run badTime = tool("token", "--dir", keys.toString(), "--user", "alice", "--tier", "pro", "--ttl", "soon");
        Run typo = tool("token", "--dir", keys.toString(), "--user", "alice", "--tier", "pro", "--tll", "1h");

        assertThat(List.of(noKeys, badUser, badTime, typo)).allSatisfy(run -> {
            assertThat(run.exitCode()).isEqualTo(2);
            assertThat(run.out()).isEmpty();
        });
        assertThat(noKeys.err()).contains("keys");
        assertThat(badUser.err()).contains("--user");
        assertThat(badTime.err()).contains("--ttl");
        assertThat(typo.err()).contains("--tll");
    }
}
