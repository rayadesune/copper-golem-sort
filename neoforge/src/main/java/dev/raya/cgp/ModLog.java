package dev.raya.cgp;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Append-only log for this mod, with a hard disk budget.
 *
 * <p>The server's own latest.log has no size cap, so a mod that logs per-event can grow it without
 * limit. This module once filled 170 MB in a morning that way. Everything it writes now goes to its
 * own file, which is rolled: at most {@code keep + 1} files of {@code maxBytes}.
 *
 * <p>Logging must never break gameplay: a failed write disables the writer instead of throwing.
 */
public final class ModLog {

	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

	private static File dir;
	private static String base = "mod";
	private static long maxBytes = 8L << 20;
	private static int keep = 2;
	private static long size;
	private static boolean ready;

	private ModLog() {
	}

	/**
	 * @param logDir   directory to write into (created if missing)
	 * @param name     file stem, e.g. {@code cgp} -> {@code cgp.log}
	 * @param capBytes per-file limit before rolling
	 * @param keepFiles how many rolled backups to retain
	 */
	public static synchronized void init(File logDir, String name, long capBytes, int keepFiles) {
		dir = logDir;
		base = name;
		maxBytes = Math.max(64 * 1024L, capBytes);
		keep = Math.max(1, keepFiles);
		boolean made = logDir.exists() || logDir.mkdirs();
		ready = made && logDir.isDirectory();
		File current = new File(dir, base + ".log");
		size = current.exists() ? current.length() : 0L;
	}

	public static synchronized void info(String format, Object... args) {
		if (!ready) {
			return;
		}
		String message = args.length == 0 ? format : fill(format, args);
		String line = "[" + LocalDateTime.now().format(STAMP) + "] [INFO] " + message + System.lineSeparator();
		byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
		if (size + bytes.length > maxBytes) {
			rotate();
		}
		try (FileOutputStream out = new FileOutputStream(new File(dir, base + ".log"), true)) {
			out.write(bytes);
			size += bytes.length;
		} catch (IOException e) {
			// A broken log file is not worth a crash loop.
			ready = false;
		}
	}

	/**
	 * SLF4J-style {@code {}} substitution, done here so the mod does not depend on slf4j internals
	 * whose signatures differ between 1.7 and 2.x.
	 */
	private static String fill(String pattern, Object[] args) {
		StringBuilder sb = new StringBuilder(pattern.length() + 32);
		int arg = 0;
		int from = 0;
		while (arg < args.length) {
			int at = pattern.indexOf("{}", from);
			if (at < 0) {
				break;
			}
			sb.append(pattern, from, at).append(args[arg++]);
			from = at + 2;
		}
		return sb.append(pattern, from, pattern.length()).toString();
	}

	private static void rotate() {
		new File(dir, base + "." + keep + ".log").delete();
		for (int i = keep - 1; i >= 1; i--) {
			File from = new File(dir, base + "." + i + ".log");
			if (from.exists()) {
				from.renameTo(new File(dir, base + "." + (i + 1) + ".log"));
			}
		}
		File current = new File(dir, base + ".log");
		if (current.exists()) {
			current.renameTo(new File(dir, base + ".1.log"));
		}
		size = 0L;
	}
}
