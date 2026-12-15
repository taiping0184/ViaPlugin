package viaplugin.testing;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ThirdPartyChecksTest {
    @Test
    void ansiColorsMaySplitCommandOutputButNotReplaceIt() {
        var checks = ThirdPartyIntegrationMain.evaluateFunctionalChecks(List.of(
                "[TAB] \033[36mTAB v5.0.7\033[0m", "\033[93m/\033[92msr applyskin <selector>"));
        var help = checks.stream().filter(c -> List.of("tab-command", "skinsrestorer-command-help")
                .contains(c.get("id"))).toList();
        assertEquals(2, help.size());
        assertTrue(ThirdPartyIntegrationMain.completed(true, "0", help));
        assertFalse(ThirdPartyIntegrationMain.completed(true, "0", checks));
        assertFalse(ThirdPartyIntegrationMain.completed(true, "1", help));
        assertFalse(ThirdPartyIntegrationMain.completed(true, "0", List.of()));
        assertFalse(ThirdPartyIntegrationMain.completed(false, "0", List.of(Map.of("status", "PASS"))));
    }
}
