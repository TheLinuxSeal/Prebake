package graalmc.cli;

/** Thrown for bad command-line input; the message is shown together with the usage text. */
final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;

    UsageException(String message) {
        super(message);
    }
}
