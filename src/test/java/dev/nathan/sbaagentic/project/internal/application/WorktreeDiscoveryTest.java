package dev.nathan.sbaagentic.project.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreeDiscoveryTest {
    @Test
    void linkedWorktreesValidatePointerIdentityAndCommondirMtime(@TempDir Path folder) throws Exception {
        Path root = Files.createDirectory(folder.resolve("checkout"));
        Path cwd = Files.createDirectory(root.resolve("src"));
        Path one = Files.createDirectories(folder.resolve("one/.git/worktrees/test"));
        Path two = Files.createDirectories(folder.resolve("two/.git/worktrees/test"));
        Files.writeString(one.resolve("commondir"), "../..");
        Path common = Files.writeString(two.resolve("commondir"), "../..");
        Path pointer = Files.writeString(root.resolve(".git"), "gitdir: " + one);
        WorktreeDiscovery cache = new WorktreeDiscovery();
        var first = cache.lookup(cwd.toString(), false);
        assertThat(first.owner()).isEqualTo(folder.resolve("one").toString());
        assertThat(cache.lookup(cwd.toString(), false)).isSameAs(first);

        Path replacement = Files.writeString(folder.resolve("replacement"), "gitdir: " + two);
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(pointer));
        Files.move(replacement, pointer, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        var second = cache.lookup(cwd.toString(), false);
        assertThat(second.owner()).isEqualTo(folder.resolve("two").toString());
        FileTime changed = FileTime.fromMillis(Files.getLastModifiedTime(common).toMillis() + 2000);
        Files.writeString(common, "../xx");
        Files.setLastModifiedTime(common, changed);
        assertThat(cache.lookup(cwd.toString(), false).owner()).isNull();
    }

    @Test
    void capacityEvictsTheLeastRecentlyUsedKey() {
        Map<String, String> cache = WorktreeDiscovery.boundedCache();
        for (int i = 0; i < 4096; i++) {
            cache.put(String.valueOf(i), "value");
        }
        cache.get("0");
        cache.put("extra", "value");
        assertThat(cache).hasSize(4096).containsKey("0").doesNotContainKey("1");
    }
}
