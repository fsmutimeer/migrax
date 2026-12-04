package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;

/** A table-per-class root under Activity: every table of the hierarchy has the key. */
@Entity
@Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
public class Shape extends Activity {
}
