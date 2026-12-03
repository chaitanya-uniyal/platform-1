package com.platform1.discount.migration.decommission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.ToolkitCommand;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

class DecommissionUnitTest {

    @Test
    void aDirectoryIsRequiredAndADestructiveCommandMustNameItsSnapshot() {
        assertThatThrownBy(() -> new DecommissionProperties(null, 0)).hasMessageContaining("snapshot-dir");
        assertThatThrownBy(() -> new DecommissionProperties(Path.of("s"), -1)).hasMessageContaining(">= 0");
        assertThatThrownBy(() -> new DecommissionProperties(Path.of("s"), 0).requiredSnapshotId("decommission-delete"))
                .hasMessageContaining("--decommission.snapshot-id");
        assertThat(new DecommissionProperties(Path.of("s"), 7).requiredSnapshotId("decommission-delete")).isEqualTo(7);
    }

    @Test
    void aGuardsRefusalKeepsItsWordsAndAnythingElseIsAFailure() {
        assertThat(OldStoreArchive.translate(new SQLException("the guard says no", "23514")))
                .isInstanceOf(DecommissionRefusedException.class).hasMessage("the guard says no");
        assertThat(OldStoreArchive.translate(new PSQLException("refused without a server message", PSQLState.CHECK_VIOLATION)))
                .isInstanceOf(DecommissionRefusedException.class).hasMessage("refused without a server message");
        assertThat(OldStoreArchive.translate(new SQLException("connection refused", "08001")))
                .isInstanceOf(IllegalStateException.class).hasMessage("connection refused");
    }

    @Test
    void eachOutcomeHasItsExitCode() {
        assertThat(new DecommissionCommands.Command("c", "d", () -> "RESULT c").run()).isEqualTo(ToolkitCommand.OK);
        assertThat(new DecommissionCommands.Command("c", "d", () -> {
            throw new DecommissionRefusedException("no");
        }).run()).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(new DecommissionCommands.Command("c", "d", () -> {
            throw new IllegalArgumentException("name it");
        }).run()).isEqualTo(ToolkitCommand.USAGE);
        DecommissionCommands.Command c = new DecommissionCommands.Command("c", "d", () -> "x");
        assertThat(c.name()).isEqualTo("c");
        assertThat(c.description()).isEqualTo("d");
    }
}
