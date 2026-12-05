package com.loanmanagement.acceptance;

import com.loanmanagement.acceptance.domain.TurkishConsumerCreditCalculator;
import com.loanmanagement.acceptance.domain.TurkishConsumerCreditCalculator.DisclosureComputation;
import com.loanmanagement.acceptance.infrastructure.MutableLendClock;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LendAcceptanceUnitAndArchTest {

    @Test
    void turkishConsumerCreditCalculatorReconcilesScheduleSumAndTaxes() {
        DisclosureComputation calc = TurkishConsumerCreditCalculator.calculate(
                2_000_000L, 349, 12, LocalDate.of(2026, 12, 5));
        assertThat(calc.bsmvMinor()).isPositive();
        assertThat(calc.kkdfMinor()).isPositive();
        long sum = calc.schedule().stream()
                .mapToLong(TurkishConsumerCreditCalculator.ScheduleLine::amountMinor)
                .sum();
        assertThat(sum).isEqualTo(calc.totalRepaymentMinor());
        assertThat(TurkishConsumerCreditCalculator.parseMinorUnits("500.00")).isEqualTo(50_000L);
        assertThat(TurkishConsumerCreditCalculator.parseBpsFromPercent("3.49")).isEqualTo(349);

        assertThatThrownBy(() -> TurkishConsumerCreditCalculator.calculate(0L, 349, 12, LocalDate.now()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mutableClockSupportsAdvanceRewindAndZones() {
        MutableLendClock clock = new MutableLendClock();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(clock.withZone(ZoneOffset.UTC)).isSameAs(clock);
        clock.advance(Duration.ofDays(2));
        assertThat(clock.instant()).isAfter(MutableLendClock.DEFAULT_INITIAL);
        clock.rewind(Duration.ofDays(2));
        assertThat(clock.instant()).isEqualTo(MutableLendClock.DEFAULT_INITIAL);
    }

    @Test
    void acceptanceSourcesEnforceHexagonalIsolationAndZeroOpenFinanceOrMapControllerUsage() throws IOException {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.loanmanagement.acceptance");

        noClasses().that().resideInAPackage("..domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..application..", "..infrastructure..", "org.springframework..")
                .check(classes);

        noClasses().that().resideInAPackage("..application..")
                .should().dependOnClassesThat().resideInAnyPackage("..infrastructure..")
                .check(classes);

        Path mainDir = locateRepoRoot().resolve("lend-acceptance-tests/src/main/java");
        try (Stream<Path> walk = Files.walk(mainDir)) {
            List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).toList();
            assertThat(files).isNotEmpty();
            for (Path file : files) {
                String content = Files.readString(file);
                assertThat(content).doesNotContain("openfinance");
                assertThat(content).doesNotContain("openbanking");
                assertThat(content).doesNotContain("opf.");
                if (file.getFileName().toString().endsWith("Controller.java")) {
                    assertThat(content).doesNotContain("Map<String, Object>");
                }
            }
        }
    }

    private static Path locateRepoRoot() throws IOException {
        for (Path candidate : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            if (Files.exists(candidate.resolve("settings.gradle"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IOException("Unable to locate repo root");
    }
}
