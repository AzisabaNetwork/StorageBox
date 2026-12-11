package xyz.acrylicstyle.storageBox.listener;

import com.gmail.nossr50.config.GeneralConfig;
import com.gmail.nossr50.datatypes.skills.PrimarySkillType;
import com.gmail.nossr50.mcMMO;
import org.bukkit.Material;
import org.jetbrains.annotations.NotNull;

/**
 * The one place that touches mcMMO's classes for block drops. Only called while mcMMO is enabled, so StorageBox
 * loads without mcMMO.
 */
final class McMMODoubleDrops {
    private McMMODoubleDrops() {
    }

    static boolean isEnabled(@NotNull Material type) {
        GeneralConfig config = mcMMO.p == null ? null : mcMMO.p.getGeneralConfig();
        if (config == null) return false;
        return config.getDoubleDropsEnabled(PrimarySkillType.MINING, type)
                || config.getDoubleDropsEnabled(PrimarySkillType.HERBALISM, type)
                || config.getDoubleDropsEnabled(PrimarySkillType.WOODCUTTING, type);
    }
}
