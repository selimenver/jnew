import java.util.Arrays;

/** Parses the jnew command line and delegates work to the relevant component. */
public final class CommandParser {
    private static final String VERSION = "1.0.0";

    private CommandParser() { }

    public static int execute(String[] args) {
        if (args.length == 0) {
            printHelp();
            return 0;
        }
        if (isHelp(args[0])) {
            printHelp();
            return 0;
        }
        if (isVersion(args[0])) {
            System.out.println("jnew " + VERSION);
            return 0;
        }

        String command = args[0];
        String[] options = Arrays.copyOfRange(args, 1, args.length);
        if (Arrays.stream(options).anyMatch(CommandParser::isHelp)) {
            printCommandHelp(command);
            return knownCommand(command) ? 0 : error("Unknown command '" + command + "'.", "Run 'jnew --help' to see available commands.");
        }

        return switch (command) {
            case "list" -> noOptions(command, options, () -> { ProjectGenerator.list(); return 0; });
            case "new" -> create(options);
            case "build" -> noOptions(command, options, ProjectBuilder::build);
            case "run" -> run(options);
            case "clean" -> noOptions(command, options, ProjectManager::clean);
            case "info" -> noOptions(command, options, ProjectManager::info);
            default -> error("Unknown command '" + command + "'.", "Run 'jnew --help' to see available commands.");
        };
    }

    private static int create(String[] args) {
        if (args.length == 0) return usageError("new", "A template name is required.");
        String template = args[0];
        String name = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("-n") || args[i].equals("--name")) {
                if (name != null) return usageError("new", "Specify the project name only once.");
                if (++i >= args.length) return usageError("new", "The project name is missing after " + args[i - 1] + ".");
                name = args[i];
            } else {
                return usageError("new", "Unknown option or extra argument '" + args[i] + "'.");
            }
        }
        if (name == null) return usageError("new", "A project name is required (use -n <name>). ");
        return ProjectGenerator.create(template, name);
    }

    private static int run(String[] args) {
        String mainClass = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--main")) {
                if (mainClass != null) return usageError("run", "Specify --main only once.");
                if (++i >= args.length || args[i].startsWith("-")) return usageError("run", "A class name is required after --main.");
                mainClass = args[i];
            } else {
                return usageError("run", "Unknown option or extra argument '" + args[i] + "'.");
            }
        }
        return ProjectRunner.run(mainClass);
    }

    private static int noOptions(String command, String[] args, Action action) {
        if (args.length != 0) return usageError(command, "This command does not accept arguments.");
        return action.run();
    }

    private static int usageError(String command, String message) {
        return error(message, "Usage: " + commandUsage(command));
    }

    static int error(String message, String hint) {
        System.err.println("Error: " + message);
        if (hint != null && !hint.isBlank()) System.err.println("  " + hint);
        return 2;
    }

    private static boolean isHelp(String arg) { return arg.equals("--help") || arg.equals("-h"); }
    private static boolean isVersion(String arg) { return arg.equals("--version") || arg.equals("-v"); }
    private static boolean knownCommand(String command) { return switch (command) { case "list", "new", "build", "run", "clean", "info" -> true; default -> false; }; }

    private static void printCommandHelp(String command) {
        if (knownCommand(command)) System.out.println("Usage: jnew " + commandUsage(command));
        else printHelp();
    }

    private static String commandUsage(String command) {
        return switch (command) {
            case "new" -> "new <console|library> -n <name>";
            case "run" -> "run [--main <fully-qualified-class>]";
            case "build", "clean", "info", "list" -> command;
            default -> "--help";
        };
    }

    private static void printHelp() {
        System.out.println("""
                jnew 1.0.0 - Java project generator

                Usage: jnew <command> [options]

                Commands:
                  new <template> -n <name>  Create a console or library project
                  list                      List available templates
                  build                     Compile sources from ./src into ./build
                  run [--main <class>]      Build and run a project entry point
                  clean                     Remove generated ./build output
                  info                      Show information about the current project
                  --version, -v             Show the version
                  --help, -h                Show this help

                Run 'jnew <command> --help' for command usage.
                """);
    }

    @FunctionalInterface private interface Action { int run(); }
}
