package blaze.db.impl.index.cursor;

import blaze.db.impl.index.IndexHandle;

import static java.util.Objects.requireNonNull;

/**
 * The union of child cursors.
 * <p>
 * The current index handle is the union of the current index handles of all
 * children at the smallest id.
 * <p>
 * The children are held in a binary min-heap of their current ids, stored in
 * two parallel arrays of the children and their cached current ids. The
 * children of slot {@code i} are at {@code 2i+1} and {@code 2i+2}. Exhausted
 * children are moved behind the heap, so that the arrays never change their
 * size and {@link #close()} closes all children.
 */
public final class UnionCursor implements IndexHandleCursor {

    private final IndexHandleCursor[] cursors;
    private final String[] ids;
    private int size;
    private IndexHandle current;

    /**
     * Creates the union of {@code cursors}, which have to be opened already.
     * <p>
     * Takes ownership of {@code cursors}, so that closing the union closes
     * them.
     */
    public UnionCursor(IndexHandleCursor[] cursors) {
        this.cursors = requireNonNull(cursors);
        this.ids = new String[cursors.length];
        for (int i = 0; i < cursors.length; i++) {
            var handle = cursors[i].current();
            if (handle != null) {
                var cursor = cursors[i];
                cursors[i] = cursors[size];
                cursors[size] = cursor;
                ids[size] = handle.id();
                size++;
            }
        }
        for (int i = size / 2 - 1; i >= 0; i--) {
            siftDown(i);
        }
        updateCurrent();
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
        var id = ids[0];
        while (size > 0 && ids[0].equals(id)) {
            cursors[0].next();
            updateTop();
        }
        updateCurrent();
    }

    @Override
    public void advance(String id) {
        requireNonNull(id);
        if (current == null || current.id().compareTo(id) >= 0) {
            return;
        }
        while (size > 0 && ids[0].compareTo(id) < 0) {
            cursors[0].advance(id);
            updateTop();
        }
        updateCurrent();
    }

    @Override
    public void close() {
        Cursors.closeAll(cursors);
    }

    /**
     * Updates the heap after the child at the top moved forward.
     */
    private void updateTop() {
        var handle = cursors[0].current();
        if (handle == null) {
            size--;
            var exhausted = cursors[0];
            cursors[0] = cursors[size];
            ids[0] = ids[size];
            cursors[size] = exhausted;
            ids[size] = null;
        } else {
            ids[0] = handle.id();
        }
        siftDown(0);
    }

    private void siftDown(int i) {
        var cursor = cursors[i];
        var id = ids[i];
        while (true) {
            int child = 2 * i + 1;
            if (child >= size) {
                break;
            }
            int right = child + 1;
            if (right < size && ids[right].compareTo(ids[child]) < 0) {
                child = right;
            }
            if (ids[child].compareTo(id) >= 0) {
                break;
            }
            cursors[i] = cursors[child];
            ids[i] = ids[child];
            i = child;
        }
        cursors[i] = cursor;
        ids[i] = id;
    }

    private void updateCurrent() {
        current = size == 0 ? null : union(0, ids[0], null);
    }

    /**
     * Returns the union of {@code acc} and the current index handles of the
     * children in the subtree at slot {@code i} with {@code id}.
     * <p>
     * The ids of the children below a slot are at or after its id, so the
     * subtree of a slot with another id holds no child with {@code id}.
     */
    private IndexHandle union(int i, String id, IndexHandle acc) {
        if (i >= size || !ids[i].equals(id)) {
            return acc;
        }
        var handle = cursors[i].current();
        acc = acc == null ? handle : acc.union(handle);
        return union(2 * i + 2, id, union(2 * i + 1, id, acc));
    }
}
