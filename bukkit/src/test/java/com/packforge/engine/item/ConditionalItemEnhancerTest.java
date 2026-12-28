package com.packforge.engine.item;

import com.packforge.engine.config.PackForgeConfig;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConditionalItemEnhancerTest {

    @Test
    void parsesRulesFromYamlConfiguration() {
        String yaml = """
                items:
                  rules:
                    "packforge:police_badge":
                      actions:
                        cooldown-ms: 1500
                        right-click:
                          - "[player] menu"
                      conditions:
                        - id: "on_duty"
                          check: "has_perm:packforge.police && world:city"
                          name: "<aqua>Police Badge</aqua>"
                          custom-model-data: 501
                          glow: true
                """;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(new StringReader(yaml));
        Map<String, ConditionalItemEnhancer.ItemRule> rules = ConditionalItemEnhancer.parseRules(cfg.getConfigurationSection("items.rules"));

        ConditionalItemEnhancer.ItemRule rule = rules.get("packforge:police_badge");
        assertNotNull(rule);
        assertEquals(1500L, rule.cooldownMs());
        assertEquals(1, rule.rightClickActions().size());
        assertEquals("[player] menu", rule.rightClickActions().getFirst());
        assertEquals(1, rule.variants().size());
        assertEquals(501, rule.variants().getFirst().customModelData());
        assertEquals(Boolean.TRUE, rule.variants().getFirst().glow());
    }

    @Test
    void evaluatesBooleanConditionsAndOrNegationJobAndBalance() {
        Set<String> perms = Set.of("packforge.police");
        assertTrue(PackForgeConfig.evaluateCondition(
                "has_perm:packforge.police && world:city && job:Police && balance>=500",
                perms::contains,
                () -> "city",
                () -> 1200.0,
                key -> "%jobsr_user_jobs%".equals(key) ? "Police" : key
        ));
        assertFalse(PackForgeConfig.evaluateCondition(
                "has_perm:packforge.police && balance>=2000",
                perms::contains,
                () -> "city",
                () -> 1200.0,
                key -> key
        ));
        assertTrue(PackForgeConfig.evaluateCondition(
                "world:survival || has_perm:packforge.police",
                perms::contains,
                () -> "city",
                () -> 0.0,
                key -> key
        ));
        assertTrue(PackForgeConfig.evaluateCondition(
                "!has_perm:packforge.banned && not_perm:packforge.banned",
                perms::contains,
                () -> "city",
                () -> 0.0,
                key -> key
        ));
    }
}
