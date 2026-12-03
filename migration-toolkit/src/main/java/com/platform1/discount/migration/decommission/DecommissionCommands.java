package com.platform1.discount.migration.decommission;

import com.platform1.discount.migration.ToolkitCommand;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The plan's step 8 as four commands, run in this order by an operator (HANDBOOK, Initiative 2 completion audit):
 * {@code decommission-snapshot}, {@code decommission-delete --decommission.snapshot-id=N}, and after the retention
 * {@code decommission-purge --decommission.snapshot-id=N}; {@code decommission-restore} is the way back until then.
 * Exit codes: 0 done, 3 refused (nothing changed), 2 usage, 1 failed (rolled back).
 */
@Configuration(proxyBeanMethods = false)
class DecommissionCommands {

    @Bean
    ToolkitCommand decommissionSnapshot(OldStoreArchive archive) {
        return new Command("decommission-snapshot",
                "under NEW_ONLY: write PostgreSQL's entitlements to a verified snapshot file (--decommission.snapshot-dir)", archive::snapshot);
    }

    @Bean
    ToolkitCommand decommissionDelete(OldStoreArchive archive) {
        return new Command("decommission-delete",
                "under NEW_ONLY: delete PostgreSQL's entitlements once snapshot --decommission.snapshot-id=N holds them", archive::delete);
    }

    @Bean
    ToolkitCommand decommissionRestore(OldStoreArchive archive) {
        return new Command("decommission-restore", "load the deleted entitlements back from their snapshot (the way back)", archive::restore);
    }

    @Bean
    ToolkitCommand decommissionPurge(OldStoreArchive archive) {
        return new Command("decommission-purge",
                "after its retention: delete snapshot --decommission.snapshot-id=N (no way back afterwards)", archive::purge);
    }

    /** One decommission step: logs its RESULT line, maps a refusal to REFUSED and a missing argument to USAGE. */
    static final class Command implements ToolkitCommand {

        private static final Logger log = LoggerFactory.getLogger(DecommissionCommands.class);

        private final String name;
        private final String description;
        private final Supplier<String> step;

        Command(String name, String description, Supplier<String> step) {
            this.name = name;
            this.description = description;
            this.step = step;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public int run() {
            try {
                log.info(step.get());
                return OK;
            } catch (IllegalArgumentException e) {
                log.error("{}: {}", name, e.getMessage());
                return USAGE;
            } catch (DecommissionRefusedException e) {
                log.error("{} refused, nothing changed: {}", name, e.getMessage());
                log.info("RESULT {} refused", name);
                return REFUSED;
            }
        }
    }
}
