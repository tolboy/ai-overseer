package dev.oseer.cli;

import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.JudgeCommand;
import dev.oseer.run.RunReadiness;
import dev.oseer.run.TaskRouting;

import java.util.LinkedHashMap;
import java.util.Map;

import static dev.oseer.cli.CliOptions.hasFlag;
import static dev.oseer.cli.CliOptions.optionalMinutes;
import static dev.oseer.cli.DecisionSupervisor.decisionPage;
import static dev.oseer.cli.DecisionSupervisor.superviseGates;
import static dev.oseer.cli.RunPresentation.narration;
import static dev.oseer.cli.RunPresentation.surfaceChain;
import static dev.oseer.cli.RunPresentation.writeRunReport;

/** CLI entry point for {@code oseer judge}. */
final class JudgeCli {
    private JudgeCli() {}

    static int judge(String[] args, RunObservation observation) throws Exception {
        if (hasFlag(args, "--help") || hasFlag(args, "-h")) {
            CliHelp.printJudge();
            return 0;
        }
        JudgeCommand.Options options = JudgeCommand.parse(args);
        UserConfig user = RunCommand.reviewers(UserConfig.load(), args, null, null);
        Integer waitForGate = optionalMinutes(args, "--wait-for-gate");

        JudgeCommand command = new JudgeCommand(new ProcessRunner(), narration(args))
                .withTaskRouting(TaskRouting.live())
                .withReadiness(RunReadiness.live(new ProcessRunner()))
                .withWorkspace(observation.forRun(args), !hasFlag(args, "--no-workspace-status"))
                .withOrcaGate(!hasFlag(args, "--no-orca-gate"))
                .withOverride(RunOverride.fromArgs(args));

        JudgeCommand.Outcome outcome = command.run(options, user);
        Map<String, Object> report = new LinkedHashMap<>(outcome.report());

        if (!options.gatesOnly() && !options.dryRun() && outcome.root() != null) {
            String reportPath = writeRunReport(outcome.root(), outcome.runId());
            if (reportPath != null) report.put("report_path", reportPath);
            // Unlike `oseer run` / `oseer do`, `oseer judge` returns immediately at the human
            // gate so external orchestrators (Orca, GSD, Superpowers, scripts) do not hang for
            // an hour. Pass `--wait-for-gate N` explicitly when you want to wait for the answer.
            if (waitForGate != null && outcome.summaryReport() != null
                    && outcome.summaryReport().get("decision_path") != null) {
                ApproveEnv env = ApproveEnv.realtime().withObservation(observation);
                report.putAll(superviseGates(outcome.root(), outcome.runId(), outcome.summaryReport(),
                        args, env, ContinuationCommand::startAdvance,
                        decisionPage(args, waitForGate, env)));
            }
        }
        surfaceChain(report);
        return CliOutput.report(report);
    }
}
