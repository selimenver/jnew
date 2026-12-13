import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Java 8-compatible launcher bootstrap that checks the runtime before loading jnew. */
public final class RuntimeCheck {
    private static final int REQUIRED_FEATURE = 17;

    private RuntimeCheck() { }

    public static void main(String[] args) throws Throwable {
        int feature = runtimeFeature();
        if (feature < REQUIRED_FEATURE) {
            System.err.println("jnew requires Java " + REQUIRED_FEATURE + " or newer, but the selected runtime is Java " + feature + ".");
            System.err.println("Set JAVA_HOME to a Java 17 or newer installation, or update PATH, then open a new terminal.");
            System.exit(1);
            return;
        }

        Method entryPoint;
        try {
            entryPoint = Class.forName("Main").getMethod("main", String[].class);
        } catch (ReflectiveOperationException e) {
            System.err.println("jnew could not start its application: " + e.getMessage());
            System.exit(1);
            return;
        }

        try {
            entryPoint.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            // Preserve Main's normal uncaught-exception behavior rather than printing
            // the wrapped cause and replacing it with a generic bootstrap failure.
            throw e.getCause();
        }
    }

    private static int runtimeFeature() {
        String value = System.getProperty("java.specification.version", "");
        if (value.startsWith("1.")) value = value.substring(2);
        int end = 0;
        while (end < value.length() && Character.isDigit(value.charAt(end))) end++;
        if (end == 0) return 0;
        try {
            return Integer.parseInt(value.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
