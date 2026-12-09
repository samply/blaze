package blaze.db.impl.index.cursor;

import blaze.db.impl.index.IndexHandle;

import static java.util.Objects.requireNonNull;

/**
 * The intersection of child cursors.
 * <p>
 * Leads with its first child and advances the others to the id of the lead,
 * like a leapfrog join. If a child ends up after that id, the lead is advanced
 * to the id of that child. If all children are at the id, the current index
 * handle is the intersection of their current index handles. If they share no
 * version, the lead moves on.
 */
public final class IntersectionCursor implements IndexHandleCursor {

    private final IndexHandleCursor[] cursors;
    private IndexHandle current;

    /**
     * Creates the intersection of {@code cursors}, which have to be opened
     * already. There has to be at least one cursor.
     * <p>
     * Takes ownership of {@code cursors}, so that closing the intersection
     * closes them.
     */
    public IntersectionCursor(IndexHandleCursor[] cursors) {
        this.cursors = requireNonNull(cursors);
        if (cursors.length == 0) {
            throw new IllegalArgumentException("no cursors");
        }
        leapfrog();
    }

    @Override
    public IndexHandle current() {
        return current;
    }

    @Override
    public void next() {
        if (current == null) {
            return;
        }
        cursors[0].next();
        leapfrog();
    }

    @Override
    public void advance(String id) {
        requireNonNull(id);
        if (current == null || current.id().compareTo(id) >= 0) {
            return;
        }
        cursors[0].advance(id);
        leapfrog();
    }

    @Override
    public void close() {
        Cursors.closeAll(cursors);
    }

    private void leapfrog() {
        var lead = cursors[0];
        outer:
        for (var leadHandle = lead.current(); leadHandle != null; leadHandle = lead.current()) {
            var target = leadHandle.id();
            for (int i = 1; i < cursors.length; i++) {
                var cursor = cursors[i];
                cursor.advance(target);
                var handle = cursor.current();
                if (handle == null) {
                    break outer;
                }
                if (!handle.id().equals(target)) {
                    lead.advance(handle.id());
                    continue outer;
                }
            }
            var intersection = intersection(leadHandle);
            if (intersection != null) {
                current = intersection;
                return;
            }
            lead.next();
        }
        current = null;
    }

    /**
     * Returns the intersection of {@code leadHandle} and the current index
     * handles of all other children, which are at its id, or {@code null} if
     * they share no version.
     */
    private IndexHandle intersection(IndexHandle leadHandle) {
        var result = leadHandle;
        for (int i = 1; i < cursors.length && result != null; i++) {
            result = result.intersection(cursors[i].current());
        }
        return result;
    }
}
