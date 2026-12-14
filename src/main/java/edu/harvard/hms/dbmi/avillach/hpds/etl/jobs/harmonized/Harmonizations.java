package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.ConfigException;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Every {@link HarmonizationSource} bean, by id. */
@Component
public class Harmonizations {

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]*");

    private final Map<String, HarmonizationSource> byId = new TreeMap<>();

    public Harmonizations(List<HarmonizationSource> sources) {
        for (HarmonizationSource s : sources) {
            if (!ID.matcher(s.id()).matches()) {
                // It names a schema and a file suffix: keep it to what is safe in both unquoted.
                throw new IllegalStateException("Harmonization id '" + s.id() + "' must match " + ID.pattern());
            }
            if (byId.put(s.id(), s) != null) {
                throw new IllegalStateException("Two harmonizations share the id '" + s.id() + "'");
            }
        }
    }

    /** @throws ConfigException naming the known ids when {@code id} is not one of them */
    public HarmonizationSource get(String id) {
        HarmonizationSource s = byId.get(id == null ? null : id.trim());
        if (s == null) {
            throw new ConfigException("Unknown harmonization '" + id + "'; known: " + String.join(", ", byId.keySet()));
        }
        return s;
    }

    public boolean contains(String id) {
        return id != null && byId.containsKey(id.trim());
    }

    public List<String> ids() {
        return List.copyOf(byId.keySet());
    }
}
