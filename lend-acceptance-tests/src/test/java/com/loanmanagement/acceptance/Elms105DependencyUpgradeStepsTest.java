package com.loanmanagement.acceptance;

import com.loanmanagement.acceptance.steps.Elms105DependencyUpgradeSteps;
import org.junit.jupiter.api.Test;

class Elms105DependencyUpgradeStepsTest {

    @Test
    void executesHappyNegativeAndIdempotentUpgradeGateScenariosEndToEnd() throws Exception {
        Elms105DependencyUpgradeSteps steps = new Elms105DependencyUpgradeSteps();

        // Scenario 1: Happy path
        steps.theRepositoryWorkspaceIsEvaluatedForDependencyModernization("ELMS-105");
        steps.theDependencyUpgradeAndFeatureAdoptionGateVerificationRuns();
        steps.java25LtsToolchainsAlignedDependencyTargetsAndDigestPinnedDockerfilesPass();
        steps.theReleaseNotesDiffReportAndJustifiedNoAdoptionRecordPassWithZeroOpenViolations();

        // Scenario 2: Fail-closed negative path
        steps.aCandidateWorkspaceThatViolatesDependencyModernizationRules("ELMS-105");
        steps.theDependencyUpgradeAndFeatureAdoptionGateVerificationRunsOnTheInvalidCandidate();
        steps.theGateRejectsTheCandidateWithExplicitViolationCodesAndWritesZeroPartialState();

        // Scenario 3: Idempotent consecutive evaluations
        steps.theRepositoryWorkspaceIsEvaluatedForDependencyModernization("ELMS-105");
        steps.theDependencyUpgradeAndFeatureAdoptionGateVerificationRunsTwiceConsecutively();
        steps.bothEvaluationReportsAreIdenticalAndNoDuplicateFilesOrSideEffectsAreCreated();
    }
}
