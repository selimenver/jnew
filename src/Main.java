public final class Main {
    private Main() { }

    public static void main(String[] args) {
        int exitCode = CommandParser.execute(args);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }
}
