package sample;

// ViaDev migration sample: in Paper 26.1.2 this type was io.papermc.paper.configuration.type.Duration;
// in 26.3 the indexed target has io.papermc.paper.configuration.type.time.Duration (same simple name).
import io.papermc.paper.configuration.type.Duration;

public class DurationMigrationSample {
    private Duration duration;

    public Duration getDuration() {
        return duration;
    }
}
