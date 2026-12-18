package prebake.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/**
 * {@code prebake profile}: where a launch spent its time, from a Java Flight Recorder file, in the phases of
 * {@link StartupPhases}. It prints what the game's main thread did over time, and the time of each phase on the main
 * thread and on all threads; {@code --phase} lists the methods inside phases.
 *
 * <p>Samples are JDK 25's CPU-time samples ({@code jdk.CPUTimeSample}) when the recording has them: each stands for
 * the CPU time between two samples of one thread, so phases come out in milliseconds of CPU. Otherwise it reads the
 * usual execution samples, which sample at most a few running threads at a time and so only give shares.
 *
 * <p>Only method names leave the recording, so the report can be shared; the recording itself holds the JVM's
 * command line and environment.
 */
final class ProfileCommand {
    static final String CPU_SAMPLE = "jdk.CPUTimeSample";
    static final String EXECUTION_SAMPLE = "jdk.ExecutionSample";
    static final String RECORDING_OPTIONS = "-XX:FlightRecorderOptions=stackdepth=256 "
            + "-XX:StartFlightRecording=filename=startup.jfr,settings=profile," + CPU_SAMPLE + "#enabled=true";

    /** The timeline's step. */
    private static final double STEP_S = 0.5;
    private static final int TABLE_ROWS = 25;

    private ProfileCommand() {
    }

    static int run(List<String> args) throws Exception {
        Path file = null;
        String phase = null;
        String thread = null;
        double until = Double.POSITIVE_INFINITY;

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);

            switch (arg) {
                case "--phase" -> phase = value(args, ++i, arg);
                case "--thread" -> thread = value(args, ++i, arg);
                case "--until" -> {
                    String value = value(args, ++i, arg);
                    try {
                        until = Double.parseDouble(value);
                    } catch (NumberFormatException e) {
                        throw new UsageException("--until takes seconds, e.g. --until 30: " + value);
                    }
                }
                default -> {
                    if (arg.startsWith("--") || file != null) throw new UsageException("unknown profile option '" + arg + "'");
                    file = Path.of(arg);
                }
            }
        }

        if (file == null) throw new UsageException("profile needs a recording: prebake profile startup.jfr");
        if (!Files.isRegularFile(file)) throw new UsageException("no such recording: " + file);

        Report report = Report.read(file, thread, until, phase);
        report.print(System.out, file, phase);
        return 0;
    }

    private static String value(List<String> args, int i, String option) throws UsageException {
        if (i >= args.size()) throw new UsageException(option + " needs a value");
        return args.get(i);
    }

    /** What one pass over a recording found. */
    static final class Report {
        Instant jvmStart;
        int jvms;
        long beforeStart;
        boolean cpuTime;
        boolean client;
        long samples;
        long failed;
        long truncated;
        double until;
        final Set<String> mainNames = new LinkedHashSet<>();
        final Map<String, Double> main = new HashMap<>();
        final Map<String, Double> all = new HashMap<>();
        final Map<String, double[]> seen = new HashMap<>(); // phase -> first, last (s), main thread
        final TreeMap<Integer, Map<String, Double>> timeline = new TreeMap<>();
        final Map<String, Long> inside = new HashMap<>();
        final Map<String, Long> leaves = new HashMap<>();
        long insideSamples;
        long insideMain;

        static Report read(Path file, String thread, double until, String phaseFilter) throws IOException {
            Report report = new Report();
            report.until = until;

            // First pass: when the JVM started, which samples there are, and which thread is the game's main thread.
            Map<String, Set<Long>> threadIds = new HashMap<>();
            Set<Instant> starts = new HashSet<>();
            Instant[] first = {null};
            boolean[] cpu = {false};
            boolean[] client = {false};
            forEachEvent(file, event -> {
                String type = event.getEventType().getName();
                if (type.equals("jdk.JVMInformation")) {
                    starts.add(event.getInstant("jvmStartTime"));
                } else if (type.equals(CPU_SAMPLE) || type.equals(EXECUTION_SAMPLE)) {
                    if (type.equals(CPU_SAMPLE) && !event.getBoolean("failed")) cpu[0] = true;
                    if (first[0] == null || event.getStartTime().isBefore(first[0])) first[0] = event.getStartTime();
                    if (!client[0] && event.getStackTrace() != null) {
                        for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                            if (frame.getMethod().getType().getName().startsWith("net.minecraft.client.")) client[0] = true;
                        }
                    }
                    RecordedThread sampled = sampledThread(event);
                    if (sampled != null && sampled.getJavaName() != null) {
                        threadIds.computeIfAbsent(sampled.getJavaName(), k -> new HashSet<>()).add(sampled.getJavaThreadId());
                    }
                }
            });
            report.cpuTime = cpu[0];
            report.client = client[0];
            // Two JVMs that ran at once and wrote to the same file leave both their recordings in it (the later one
            // adds its own on exit). Count from the newest start, normally the game's, and leave out what came before.
            report.jvms = starts.size();
            report.jvmStart = starts.stream().max(Instant::compareTo).orElse(first[0] != null ? first[0] : Instant.EPOCH);

            // A thread keeps the name JFR first saw it under, so the client's main thread, which the game renames
            // "Render thread", is usually still "main"; a client's "Server thread" is its integrated server.
            Set<Long> mainIds = new HashSet<>();
            List<String> names = thread != null ? List.of(thread)
                    : client[0] || threadIds.containsKey("Render thread") ? List.of("Render thread", "main") : List.of("main", "Server thread");
            for (String name : names) {
                Set<Long> ids = threadIds.get(name);
                if (ids == null) continue;
                mainIds.addAll(ids);
                report.mainNames.add(name);
            }
            // The same thread under another name.
            if (thread == null) {
                for (Map.Entry<String, Set<Long>> entry : threadIds.entrySet()) {
                    if (!Collections.disjoint(entry.getValue(), mainIds)) report.mainNames.add(entry.getKey());
                }
            }

            String filter = phaseFilter == null ? null : phaseFilter.toLowerCase(Locale.ROOT);
            String sampleType = report.cpuTime ? CPU_SAMPLE : EXECUTION_SAMPLE;

            forEachEvent(file, event -> {
                if (!event.getEventType().getName().equals(sampleType)) return;
                report.samples++;
                if (report.cpuTime && event.getBoolean("failed")) {
                    report.failed++;
                    return;
                }

                double t = Duration.between(report.jvmStart, event.getStartTime()).toNanos() / 1e9;
                if (t > until) return;
                if (t < 0) {
                    report.beforeStart++;
                    return;
                }

                RecordedStackTrace stack = event.getStackTrace();
                if (stack == null) {
                    report.failed++;
                    return;
                }
                if (stack.isTruncated()) report.truncated++;

                List<String> frames = new ArrayList<>(stack.getFrames().size());
                for (RecordedFrame frame : stack.getFrames().reversed()) frames.add(frameName(frame));

                String phase = StartupPhases.of(frames);
                double weight = report.cpuTime ? event.getDuration("samplingPeriod").toNanos() / 1e6 : 1;
                RecordedThread sampled = sampledThread(event);
                boolean onMain = sampled != null && mainIds.contains(sampled.getJavaThreadId());

                report.all.merge(phase, weight, Double::sum);
                if (onMain) {
                    report.main.merge(phase, weight, Double::sum);
                    double[] span = report.seen.computeIfAbsent(phase, k -> new double[] {t, t});
                    span[0] = Math.min(span[0], t);
                    span[1] = Math.max(span[1], t);
                    report.timeline.computeIfAbsent((int) Math.floor(t / STEP_S), k -> new HashMap<>()).merge(phase, weight, Double::sum);
                }

                if (filter != null && phase.toLowerCase(Locale.ROOT).contains(filter)) {
                    report.insideSamples++;
                    if (onMain) report.insideMain++;
                    Set<String> distinct = new HashSet<>();
                    for (String frame : frames) {
                        if (!StartupPhases.isJdk(frame) && distinct.add(frame)) report.inside.merge(frame, 1L, Long::sum);
                    }
                    if (!frames.isEmpty()) report.leaves.merge(frames.getLast(), 1L, Long::sum);
                }
            });

            return report;
        }

        void print(PrintStream out, Path file, String phaseFilter) {
            String unit = cpuTime ? "ms CPU" : "samples";
            long used = samples - failed;

            out.println("Recording: " + file.getFileName());
            if (cpuTime) {
                out.printf(Locale.ROOT, "Samples: CPU time (%s), %,d of them%s%n", CPU_SAMPLE, samples,
                        failed > 0 ? String.format(Locale.ROOT, ", %.1f%% without a stack", 100.0 * failed / Math.max(1, samples)) : "");
            } else {
                out.printf(Locale.ROOT, "Samples: execution samples (%s), %,d of them. These catch only a few running threads at a"
                        + " time, so the figures are shares, not times; with JDK 25 or later, record with%n  %s%n  for"
                        + " CPU time per thread.%n", EXECUTION_SAMPLE, samples, CPU_SAMPLE + "#enabled=true");
            }
            if (truncated * 100 >= Math.max(1, used)) {
                out.printf(Locale.ROOT, "Stacks cut short: %.0f%% of samples (the JVM keeps 64 frames by default; record with"
                        + " -XX:FlightRecorderOptions=stackdepth=256 to keep whole stacks)%n", 100.0 * truncated / Math.max(1, used));
            }
            String mainLabel = mainNames.isEmpty() ? "none found (see --thread)" : String.join(", ", mainNames);
            if (client && !mainNames.isEmpty() && !mainNames.contains("Render thread")) mainLabel += " (the game's Render thread)";
            out.println("Main thread: " + mainLabel);
            out.println("Times are seconds after the JVM started" + (Double.isInfinite(until) ? "" : ", up to " + until + " s") + ".");
            if (jvms > 1) {
                out.printf(Locale.ROOT, "Note: the file holds the recordings of %d JVMs that ran at the same time (a launcher's and the"
                        + " game's, say). Times count from the last one's start; %,d samples from before it are left out, and"
                        + " the others' later samples are mixed in.%n", jvms, beforeStart);
            }

            out.println();
            out.println("The main thread over time (" + STEP_S + " s steps, each under the phase it spent the most in):");
            printTimeline(out);

            out.println();
            out.println("Main thread by phase (" + unit + ", first and last seen):");
            printTable(out, main, true);

            out.println();
            out.println("All threads by phase (" + unit + "):");
            printTable(out, all, false);

            if (phaseFilter != null) {
                out.println();
                if (insideSamples == 0) {
                    out.println("No samples in a phase named like '" + phaseFilter + "'.");
                } else {
                    out.printf(Locale.ROOT, "Inside phases named like '%s': %,d samples (%,d on the main thread)%n", phaseFilter,
                            insideSamples, insideMain);
                    out.println("  methods they pass through (outside the JDK), with the share of those samples:");
                    inside.entrySet().stream()
                            .filter(e -> e.getValue() >= Math.max(2, insideSamples * 0.05))
                            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                            .limit(60)
                            .forEach(e -> out.printf(Locale.ROOT, "    %3.0f%%  %s%n", 100.0 * e.getValue() / insideSamples, e.getKey()));
                    out.println("  methods they were in:");
                    leaves.entrySet().stream()
                            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                            .limit(15)
                            .forEach(e -> out.printf(Locale.ROOT, "    %3.0f%%  %s%n", 100.0 * e.getValue() / insideSamples, e.getKey()));
                }
            } else {
                out.println();
                out.println("For the methods inside a phase: prebake profile " + file.getFileName() + " --phase \"block shape\"");
            }
        }

        private void printTimeline(PrintStream out) {
            if (timeline.isEmpty()) {
                out.println("  (no samples on the main thread)");
                return;
            }

            int from = timeline.firstKey();
            int to = timeline.lastKey();
            String current = null;
            int start = from;
            double busy = 0;

            for (int step = from; step <= to + 1; step++) {
                Map<String, Double> phases = step <= to ? timeline.get(step) : null;
                String top = step > to ? null
                        : phases == null ? (cpuTime ? "(no CPU use: waiting)" : "(no samples: waiting, or in native code)")
                        : phases.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();

                if (current != null && (step > to || !top.equals(current))) {
                    double seconds = (step - start) * STEP_S;
                    String load = cpuTime ? String.format(Locale.ROOT, "  (main thread busy %3.0f%%)", Math.min(100, busy / (seconds * 1000) * 100)) : "";
                    out.printf(Locale.ROOT, "  %6.1f-%6.1f s  %s%s%n", start * STEP_S, step * STEP_S, current, load);
                    busy = 0;
                }
                if (step > to) break;
                if (!top.equals(current)) {
                    current = top;
                    start = step;
                }
                if (phases != null) busy += phases.values().stream().mapToDouble(Double::doubleValue).sum();
            }
        }

        private void printTable(PrintStream out, Map<String, Double> phases, boolean withSpan) {
            double total = phases.values().stream().mapToDouble(Double::doubleValue).sum();
            if (total == 0) {
                out.println("  (no samples)");
                return;
            }

            List<Map.Entry<String, Double>> rows = phases.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                    .toList();
            for (Map.Entry<String, Double> row : rows.subList(0, Math.min(TABLE_ROWS, rows.size()))) {
                String span = "";
                if (withSpan) {
                    double[] seenAt = seen.get(row.getKey());
                    span = String.format(Locale.ROOT, "  %6.1f-%6.1f s", seenAt[0], seenAt[1]);
                }
                out.printf(Locale.ROOT, "  %,10.0f  %3.0f%%%s  %s%n", row.getValue(), 100 * row.getValue() / total, span, row.getKey());
            }
            if (rows.size() > TABLE_ROWS) {
                double rest = rows.subList(TABLE_ROWS, rows.size()).stream().mapToDouble(Map.Entry::getValue).sum();
                out.printf(Locale.ROOT, "  %,10.0f  %3.0f%%  (%d more)%n", rest, 100 * rest / total, rows.size() - TABLE_ROWS);
            }
        }
    }

    private static void forEachEvent(Path file, Consumer<RecordedEvent> action) throws IOException {
        try (RecordingFile recording = new RecordingFile(file)) {
            while (recording.hasMoreEvents()) action.accept(recording.readEvent());
        }
    }

    /** Execution samples name the thread they sampled; CPU-time samples are events of that thread. */
    private static RecordedThread sampledThread(RecordedEvent event) {
        return event.hasField("sampledThread") ? event.getThread("sampledThread") : event.getThread();
    }

    static String frameName(RecordedFrame frame) {
        return frame.getMethod().getType().getName() + "." + frame.getMethod().getName();
    }
}
