package eu.siacs.conversations.persistance;

/**
 * Lets the app keep some columns of the database encrypted: values pass through the codec on their way in and out. Without
 * one they are stored as they are.
 */
public final class ColumnCodec {

    public interface Codec {
        /** What to store for the value of the column in the row named by its key. */
        String encode(String column, String row, String value);

        /** The value stored for the column in the row; what is not encoded comes back as it is. */
        String decode(String column, String row, String stored);

        /** Whether a value is encoded, as one that could not be decoded yet stays. */
        default boolean isEncoded(String value) {
            return false;
        }
    }

    private static volatile Codec codec;

    private ColumnCodec() {}

    public static void set(final Codec value) {
        codec = value;
    }

    public static String encode(final String column, final String row, final String value) {
        final Codec current = codec;
        return current == null || value == null ? value : current.encode(column, row, value);
    }

    public static String decode(final String column, final String row, final String stored) {
        final Codec current = codec;
        return current == null || stored == null ? stored : current.decode(column, row, stored);
    }

    public static boolean isEncoded(final String value) {
        final Codec current = codec;
        return current != null && value != null && current.isEncoded(value);
    }
}
