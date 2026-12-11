package blaze.db.impl.index.cursor;

import blaze.db.impl.index.IndexHandle;

/**
 * A stateful position in a sequence of index handles ordered by id.
 * <p>
 * A cursor is positioned at its first index handle, or is exhausted, when it's
 * created. Ids strictly increase along {@link #next()}. A cursor is confined
 * to the thread that opened it and is closed exactly once, by the code that
 * opened it.
 */
public interface IndexHandleCursor extends AutoCloseable {

    /**
     * Returns the immutable index handle at the position or {@code null} if
     * the cursor is exhausted.
     */
    IndexHandle current();

    /**
     * Moves past the current id. Does nothing if the cursor is exhausted.
     */
    void next();

    /**
     * Moves forward to the first index handle with an id at or after
     * {@code id}.
     * <p>
     * Does nothing if the current id is at or after {@code id} or the cursor
     * is exhausted. Reaches the same position as stepping with
     * {@link #next()} while the current id is before {@code id}.
     */
    void advance(String id);

    /**
     * Releases all resources of this cursor and its children, also if some of
     * them throw.
     */
    @Override
    void close();
}
