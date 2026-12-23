package com.paymentlab.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** 소스의 import 문으로 settlement 패키지의 의존 방향을 지킨다. */
class SettlementDependencyTest {

    private static final Path ROOT = Path.of("src/main/java/com/paymentlab");
    private static final Pattern IMPORT = Pattern.compile("^\\s*import\\s+(?:static\\s+)?([\\w.*]+)\\s*;");

    /** settlement가 import해도 되는 앱 내부 패키지. */
    private static final List<String> ALLOWED_FOR_SETTLEMENT = List.of(
            "com.paymentlab.settlement.", "com.paymentlab.gateway.port.", "com.paymentlab.shared.");

    private static final Predicate<String> FORBIDDEN_IN_SETTLEMENT = name -> name.startsWith("com.paymentlab.")
            && ALLOWED_FOR_SETTLEMENT.stream().noneMatch(name::startsWith);

    private static final Predicate<String> IMPORTS_SETTLEMENT =
            name -> name.startsWith("com.paymentlab.settlement.");

    @Test
    void settlementImportsOnlyGatewayPortAndShared() {
        List<Path> files = sources(path -> path.startsWith(ROOT.resolve("settlement")));

        assertThat(files).isNotEmpty();
        assertThat(violations(files, FORBIDDEN_IN_SETTLEMENT)).isEmpty();
    }

    @Test
    void onlyOpsImportsSettlement() {
        List<Path> files = sources(path -> !path.startsWith(ROOT.resolve("settlement"))
                && !path.startsWith(ROOT.resolve("ops")));

        assertThat(files).isNotEmpty();
        assertThat(violations(files, IMPORTS_SETTLEMENT)).isEmpty();
    }

    @Test
    void importRuleCatchesViolation() {
        List<String> lines = List.of(
                "import com.paymentlab.shared.money.Money;",
                "import com.paymentlab.gateway.port.PaymentGateway;",
                "import com.paymentlab.payment.domain.Payment;",
                "import static com.paymentlab.gateway.routing.Router.route;",
                "import java.util.List;");

        assertThat(violations("Bad.java", lines, FORBIDDEN_IN_SETTLEMENT)).containsExactly(
                "Bad.java: com.paymentlab.payment.domain.Payment",
                "Bad.java: com.paymentlab.gateway.routing.Router.route");
    }

    private static List<String> violations(String fileName, List<String> lines, Predicate<String> forbidden) {
        List<String> found = new ArrayList<>();
        for (String line : lines) {
            Matcher matcher = IMPORT.matcher(line);
            if (matcher.find() && forbidden.test(matcher.group(1))) {
                found.add(fileName + ": " + matcher.group(1));
            }
        }
        return found;
    }

    private static List<String> violations(List<Path> files, Predicate<String> forbidden) {
        return files.stream().flatMap(file -> {
            try {
                return violations(file.toString(), Files.readAllLines(file), forbidden).stream();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }).toList();
    }

    private static List<Path> sources(Predicate<Path> filter) {
        try (Stream<Path> paths = Files.walk(ROOT)) {
            return paths.filter(path -> path.toString().endsWith(".java")).filter(filter).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
