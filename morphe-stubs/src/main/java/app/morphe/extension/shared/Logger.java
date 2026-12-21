package app.morphe.extension.shared;

public final class Logger {
    public interface LogMessage {
        String buildMessageString();
    }

    public static void printDebug(LogMessage message) {}
    public static void printInfo(LogMessage message) {}
    public static void printException(LogMessage message, Throwable ex) {}
}
