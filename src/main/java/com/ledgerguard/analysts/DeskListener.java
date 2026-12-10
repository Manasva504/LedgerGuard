package com.ledgerguard.analysts;

/** Told when the desk changed, for the live dashboard. Must be fast and never throw. */
public interface DeskListener {

    DeskListener NONE = new DeskListener() {
    };

    /** A case was assigned, moved, extended or decided, or an analyst was added or changed duty. */
    default void deskChanged() {
    }
}
