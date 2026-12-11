package blaze.db.impl.index.cursor;

import blaze.db.impl.index.IndexHandle;

/**
 * The cursor of an empty sequence of index handles, which holds no resources.
 */
public final class EmptyCursor implements IndexHandleCursor {

    public static final EmptyCursor INSTANCE = new EmptyCursor();

    private EmptyCursor() {
    }

    @Override
    public IndexHandle current() {
        return null;
    }

    @Override
    public void next() {
    }

    @Override
    public void advance(String id) {
    }

    @Override
    public void close() {
    }
}
