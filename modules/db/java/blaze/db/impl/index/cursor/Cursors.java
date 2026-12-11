package blaze.db.impl.index.cursor;

/**
 * Helpers of composite cursors.
 */
final class Cursors {

    private Cursors() {
    }

    /**
     * Closes all {@code cursors}, also if some of them throw, and rethrows the
     * first throwable with the later ones suppressed.
     * <p>
     * Catches every throwable, because cursors implemented in Clojure can
     * throw checked exceptions without declaring them.
     */
    static void closeAll(IndexHandleCursor[] cursors) {
        Throwable throwable = null;
        for (var cursor : cursors) {
            try {
                cursor.close();
            } catch (Throwable t) {
                if (throwable == null) {
                    throwable = t;
                } else {
                    throwable.addSuppressed(t);
                }
            }
        }
        if (throwable != null) {
            sneakyThrow(throwable);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }
}
