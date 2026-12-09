package dev.nathan.sbaagentic.recording.internal.application;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;

/** A privately parsed JSON array can keep its backing list until a redaction changes an element. */
final class RedactedJsonList extends AbstractList<Object> {
    private final List<?> original;
    private List<Object> changed;

    RedactedJsonList(List<?> original) {
        this.original = original;
    }

    List<?> result() {

        return changed == null ? original : changed;
    }

    @Override
    public Object get(int index) {

        return result().get(index);
    }

    @Override
    public int size() {

        return original.size();
    }

    @Override
    public Object set(int index, Object value) {
        Object old = get(index);
        if (old != value && !(old instanceof String text && text.equals(value))) {
            if (changed == null) {
                changed = new ArrayList<>(original);
            }
            changed.set(index, value);
        }

        return old;
    }
}
