package ru.miacomsoft.govorilka;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class GovorilkaService {

    private final String exePath;
    private final String voiceName;
    private final int speed;
    private final int timeoutSeconds;
    private final Charset consoleCharset = Charset.forName("Cp866");

    // Ссылка на текущий процесс, чтобы можно было его прервать
    private volatile Process currentProcess;

    public GovorilkaService(String exePath) {
        this(exePath, "irina", 90, 60);
    }

    public GovorilkaService(String exePath, String voiceName, int speed, int timeoutSeconds) {
        this.exePath = exePath;
        this.voiceName = voiceName;
        this.speed = speed;
        this.timeoutSeconds = timeoutSeconds;
    }

    /** Принудительно останавливает текущий запущенный процесс. */
    public void stop() {
        Process p = currentProcess;
        if (p != null && p.isAlive()) {
            System.out.println("[Govorilka] STOP requested. Destroying process...");
            p.destroyForcibly();
        }
    }

    public Result say(String text) throws Exception {
        return say(text, null, null);
    }

    public synchronized Result say(String text, String voice, Integer speedVal) throws Exception {
        String v = (voice == null || voice.isBlank()) ? voiceName : voice;
        int    s = (speedVal == null) ? speed : speedVal;

        List<String> cmd = new ArrayList<>();
        cmd.add(exePath);
        cmd.add("-E");
        cmd.add(v);
        cmd.add("-s" + s);
        cmd.add(text);
        return run(cmd);
    }

    public Result sayToWav(String text, Path outputFile) throws Exception {
        return sayToWav(text, outputFile, null, null);
    }

    public synchronized Result sayToWav(String text, Path outputFile, String voice, Integer speedVal) throws Exception {
        String v = (voice == null || voice.isBlank()) ? voiceName : voice;
        int    s = (speedVal == null) ? speed : speedVal;

        List<String> cmd = new ArrayList<>();
        cmd.add(exePath);
        cmd.add("-E");
        cmd.add(v);
        cmd.add("-s" + s);
        cmd.add("-TO");
        cmd.add(outputFile.toAbsolutePath().toString());
        cmd.add(text);
        return run(cmd);
    }

    private Result run(List<String> cmd) throws Exception {
        if (!Files.exists(Path.of(exePath))) {
            return new Result(-1, "", "[exe not found: " + exePath + "]");
        }

        StringBuilder logCmd = new StringBuilder();
        for (String a : cmd) {
            logCmd.append(a.length() > 60 ? a.substring(0, 50) + "..." : a).append(" ");
        }
        System.out.println("[Govorilka] EXEC: " + logCmd.toString().trim());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);

        long t0 = System.currentTimeMillis();
        Process proc = pb.start();
        this.currentProcess = proc; // Запоминаем процесс

        try { proc.getOutputStream().close(); } catch (Exception ignored) {}

        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();

        Thread tOut = new Thread(() -> readAll(proc.getInputStream(), out), "govorilka-stdout");
        Thread tErr = new Thread(() -> readAll(proc.getErrorStream(), err), "govorilka-stderr");
        tOut.setDaemon(true);
        tErr.setDaemon(true);
        tOut.start();
        tErr.start();

        boolean finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);

        if (!finished) {
            proc.destroyForcibly();
            proc.waitFor(5, TimeUnit.SECONDS);
            safeJoin(tOut); safeJoin(tErr);
            String stderrFinal = err + System.lineSeparator() + "[timeout " + timeoutSeconds + "s]";
            System.err.println("[Govorilka] TIMEOUT: " + stderrFinal);
            return new Result(-1, out.toString(), stderrFinal);
        }

        safeJoin(tOut); safeJoin(tErr);
        int exit = proc.exitValue();

        if (exit != 0) {
            System.err.println("[Govorilka] FAILED exitCode=" + exit + " stdout=[" + out + "] stderr=[" + err + "]");
        } else {
            System.out.println("[Govorilka] OK (" + (System.currentTimeMillis() - t0) + "ms)");
        }

        return new Result(exit, out.toString(), err.toString());
    }

    private void readAll(InputStream is, StringBuilder sb) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(is, consoleCharset))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append(System.lineSeparator());
            }
        } catch (Exception ignored) { }
    }

    private void safeJoin(Thread t) {
        try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    public record Result(int exitCode, String stdout, String stderr) {}
}