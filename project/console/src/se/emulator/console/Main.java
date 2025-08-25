package se.emulator.console;

import se.emulator.engine.EngineService;
import se.emulator.engine.EngineServiceImpl;
import se.emulator.engine.LoadResult;
import se.emulator.engine.RunResult;
import se.emulator.engine.HistoryEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;

public final class Main {

    private static final Scanner SC = new Scanner(System.in);

    public static void main(String[] args) {
        Locale.setDefault(Locale.ENGLISH); // ensure English digits/locale
        EngineService engine = new EngineServiceImpl();

        println("S-Emulator (Console) — Java 21");
        while (true) {
            printMenu();
            int choice = readIntInRange("Choose an option [1-6]: ", 1, 6);
            switch (choice) {
                case 1 -> cmdLoad(engine);
                case 2 -> cmdDisplay(engine);
                case 3 -> cmdExpand(engine);
                case 4 -> cmdRun(engine);
                case 5 -> cmdHistory(engine);
                case 6 -> {
                    println("Bye.");
                    return;
                }
            }
        }
    }

    private static void cmdLoad(EngineService engine) {
        print("Enter full XML path: ");
        String path = readLine().trim();
        if (!path.toLowerCase().endsWith(".xml")) {
            println("[ERROR] File must have .xml extension.");
            return;
        }
        LoadResult res = engine.loadSystemFile(path);
        if (res.isSuccess()) {
            println("[OK] File loaded successfully. " + res.getMessage());
        } else {
            println("[ERROR] Load failed: " + res.getMessage());
        }
    }

    private static void cmdDisplay(EngineService engine) {
        try {
            String s = engine.displayProgram();
            println(s);
        } catch (IllegalStateException ex) {
            println("[ERROR] No valid program is currently loaded. Load a valid XML first.");
        }
    }

    private static void cmdExpand(EngineService engine) {
        try {
            int max = engine.getMaxExpansionDepth();
            println("Max expansion depth: " + max);
            int depth = readIntInRange("Expand to depth [0-" + max + "]: ", 0, max);
            String expanded = engine.expandProgram(depth);
            println(expanded);
        } catch (IllegalStateException ex) {
            println("[ERROR] No valid program is currently loaded. Load a valid XML first.");
        }
    }

    private static void cmdRun(EngineService engine) {
        try {
            int max = engine.getMaxExpansionDepth();
            println("Max expansion depth: " + max);
            int depth = readIntInRange("Run with expansion depth [0-" + max + "]: ", 0, max);

            List<String> inputVars = engine.getInputVariables();
            if (inputVars.isEmpty()) {
                println("Program uses no x inputs. You can still provide any numbers; missing ones are treated as 0.");
            } else {
                println("Program input variables (in use): " + String.join(", ", inputVars));
            }

            print("Enter comma-separated inputs (e.g., 4,9,0): ");
            String raw = readLine().trim();
            List<Long> inputs = parseCsvLongs(raw);

            RunResult rr = engine.runProgram(depth, inputs);

            // 4) show the actual program that was run (expanded view)
            String expandedView = engine.expandProgram(depth);
            println("=== Program (effective) ===");
            println(expandedView);

            // 5) show y
            println("=== Result ===");
            println("y = " + rr.getY());

            // 6) show variables (y first, then x's increasing, then z's increasing)
            println("=== Variables ===");
            rr.getVariables().entrySet().stream()
                    .sorted((a, b) -> {
                        String va = a.getKey();
                        String vb = b.getKey();
                        // y first
                        if (va.equals("y") && !vb.equals("y")) return -1;
                        if (vb.equals("y") && !va.equals("y")) return 1;
                        // x... next (by index)
                        if (va.startsWith("x") && vb.startsWith("x")) {
                            return Integer.compare(intSuffix(va), intSuffix(vb));
                        }
                        if (va.startsWith("x")) return -1;
                        if (vb.startsWith("x")) return 1;
                        // z... last (by index)
                        if (va.startsWith("z") && vb.startsWith("z")) {
                            return Integer.compare(intSuffix(va), intSuffix(vb));
                        }
                        if (va.startsWith("z")) return 1;
                        if (vb.startsWith("z")) return -1;
                        return va.compareTo(vb);
                    })
                    .forEach(e -> println(e.getKey() + " = " + e.getValue()));

            // 7) cycles
            println("=== Cycles ===");
            println(String.valueOf(rr.getCycles()));

        } catch (IllegalStateException ex) {
            println("[ERROR] No valid program is currently loaded. Load a valid XML first.");
        } catch (Exception ex) {
            println("[ERROR] " + ex.getMessage());
        }
    }

    private static void cmdHistory(EngineService engine) {
        try {
            List<HistoryEntry> hist = engine.getHistory();
            if (hist == null || hist.isEmpty()) {
                println("No runs yet.");
                return;
            }
            println("# | depth | inputs | y | cycles");
            int i = 1;
            for (HistoryEntry he : hist) {
                String inputs = he.getInputs() == null ? "" : he.getInputs().toString();
                println(i + " | " + he.getDepth() + " | " + inputs + " | " + he.getY() + " | " + he.getCycles());
                i++;
            }
        } catch (IllegalStateException ex) {
            println("[ERROR] No valid program is currently loaded. Load a valid XML first.");
        }
    }

    // ---------- helpers ----------

    private static int intSuffix(String v) {
        try {
            if (v.length() >= 2) return Integer.parseInt(v.substring(1));
        } catch (NumberFormatException ignore) {}
        return Integer.MAX_VALUE;
    }

    private static List<Long> parseCsvLongs(String raw) {
        List<Long> out = new ArrayList<>();
        if (raw.isEmpty()) return out;
        String[] parts = raw.split(",");
        for (String p : parts) {
            String s = p.trim();
            if (s.isEmpty()) continue;
            try {
                long val = Long.parseLong(s);
                if (val < 0) {
                    println("[WARN] Negative numbers are not allowed; using 0 instead for: " + s);
                    val = 0;
                }
                out.add(val);
            } catch (NumberFormatException ex) {
                println("[WARN] Not a number: '" + s + "' — using 0.");
                out.add(0L);
            }
        }
        return out;
    }

    private static int readIntInRange(String prompt, int min, int max) {
        while (true) {
            print(prompt);
            String s = readLine().trim();
            try {
                int v = Integer.parseInt(s);
                if (v < min || v > max) {
                    println("[ERROR] Value must be in range [" + min + "," + max + "].");
                    continue;
                }
                return v;
            } catch (NumberFormatException ex) {
                println("[ERROR] Please enter a number.");
            }
        }
    }

    private static String readLine() {
        try {
            return SC.nextLine();
        } catch (Exception e) {
            return "";
        }
    }

    private static void printMenu() {
        println("");
        println("1) Load system XML file");
        println("2) Display program");
        println("3) Expand program");
        println("4) Run program");
        println("5) Show history");
        println("6) Exit");
    }

    private static void println(String s) {
        System.out.println(s);
    }

    private static void print(String s) {
        System.out.print(s);
    }
}
