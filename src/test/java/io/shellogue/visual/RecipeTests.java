package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/** The shipped recipes against real command output, what they must refuse, and the limits that keep untrusted output harmless. */
class RecipeTests {

    final Visualiser visual = new Visualiser(new RecipeRegistry(""));

    private JsonNode run(String command, String output) {
        return visual.visualise(command, OutputSanitizer.clean(output));
    }

    private static final String DF = """
            Filesystem      Size  Used Avail Use% Mounted on
            tmpfs           795M  192K  795M   1% /etc/hosts
            overlay          24G  2.0G   21G   9% /
            /dev/nvme0n1p7  1.5T  131G  1.3T  10% /data
            /dev/sdb1       100G   96G  4.0G  96% /mnt/my disk
            """;

    // ---------------------------------------------------------------- df

    @Test
    void dfBecomesCapacityBarsWithNumbersNotText() {
        JsonNode ds = run("df -h", DF);
        assertThat(ds).isNotNull();
        assertThat(ds.get("kind").asString()).isEqualTo("table");
        assertThat(ds.get("adapter").asString()).isEqualTo("df");
        assertThat(ds.get("title").asString()).isEqualTo("Disk utilisation");
        assertThat(ds.get("source").asString()).isEqualTo("df -h");
        assertThat(ds.get("labelColumn").asString()).isEqualTo("Mounted");
        assertThat(ds.get("valueColumn").asString()).isEqualTo("Use%");
        assertThat(ds.get("view").get("type").asString()).isEqualTo("bars");
        assertThat(ds.get("columns")).extracting(c -> c.get("name").asString()).containsExactly("Filesystem", "Size", "Used", "Avail", "Use%", "Mounted");
        assertThat(ds.get("columns").get(1).get("unit").asString()).isEqualTo("bytes");
        assertThat(ds.get("columns").get(4).get("unit").asString()).isEqualTo("percent");
        assertThat(ds.get("columns").get(0).get("type").asString()).isEqualTo("string");
        assertThat(ds.get("columns").get(1).get("type").asString()).isEqualTo("number");

        JsonNode rows = ds.get("rows");
        assertThat(rows.size()).isEqualTo(4);
        assertThat(rows.get(0).get("Size").asLong()).isEqualTo(795L * 1024 * 1024);
        assertThat(rows.get(0).get("Used").asLong()).isEqualTo(192L * 1024);
        assertThat(rows.get(0).get("Use%").asInt()).isEqualTo(1);
        assertThat(rows.get(0).get("Mounted").asString()).isEqualTo("/etc/hosts");
        assertThat(rows.get(1).get("Used").asLong()).isEqualTo(2L * 1024 * 1024 * 1024);
        assertThat(rows.get(3).get("Mounted").asString()).as("a mount point with a space stays whole").isEqualTo("/mnt/my disk");
    }

    @Test
    void dfTakesBusyBoxsAvailableHeaderToo() {
        assertThat(run("df -h", "Filesystem                Size      Used Available Use% Mounted on\noverlay                  24.0G      2.0G     21.0G   9% /\n")).isNotNull();
    }

    @Test
    void dfWithAColumnItCannotReadIsLeftAsText() {
        assertThat(run("df -h", DF.replace("  10% ", "   -  "))).as("a '-' is not a percentage: nothing is invented").isNull();
        assertThat(run("df -h", "Filesystem      Inodes IUsed   IFree IUse% Mounted on\noverlay        1000000 50000  950000    5% /\n")).as("inode counts are not sizes: the capacity recipe does not take them").isNull();
        assertThat(run("df -T", "Filesystem Type 1K-blocks Used Available Use% Mounted on\n/dev/sda1 ext4 100 50 50 50% /\n")).isNull();
        assertThat(run("df -h | grep nvme", "/dev/nvme0n1p7  1.5T  131G  1.3T  10% /data\n")).as("no header: not the table df prints").isNull();
        assertThat(run("df -h", "df: /nonexistent: No such file or directory\n")).isNull();
        assertThat(run("df -h", DF.replace("795M", "lots"))).isNull();
    }

    // ---------------------------------------------------------------- free

    @Test
    void freeInMebibytesGivesTheMemoryFigures() {
        JsonNode ds = run("free -m", """
                               total        used        free      shared  buff/cache   available
                Mem:           15872        4821        2210         312        9120       10501
                Swap:           2047           0        2047
                """);
        assertThat(ds).isNotNull();
        assertThat(ds.get("view").get("type").asString()).isEqualTo("donut");
        assertThat(ds.get("rows")).extracting(r -> r.get("Metric").asString()).containsExactly("total", "used", "free", "shared", "buff/cache", "available");
        assertThat(ds.get("rows").get(0).get("Bytes").asLong()).isEqualTo(15872L * 1024 * 1024);
        assertThat(ds.get("rows").get(5).get("Bytes").asLong()).isEqualTo(10501L * 1024 * 1024);
        assertThat(ds.get("labelColumn").asString()).isEqualTo("Metric");
        assertThat(ds.get("valueColumn").asString()).isEqualTo("Bytes");
    }

    @Test
    void freeReadsTheUnitFromTheCommandLine() {
        String out = "               total        used        free      shared  buff/cache   available\nMem:     2048      1024     512      0   512   1024\nSwap:  0 0 0\n";
        assertThat(run("free", out).get("rows").get(0).get("Bytes").asLong()).as("KiB by default").isEqualTo(2048L * 1024);
        assertThat(run("free -k", out).get("rows").get(0).get("Bytes").asLong()).isEqualTo(2048L * 1024);
        assertThat(run("free -b", out).get("rows").get(0).get("Bytes").asLong()).isEqualTo(2048L);
        assertThat(run("free -g", out).get("rows").get(0).get("Bytes").asLong()).isEqualTo(2048L * 1024 * 1024 * 1024);
        assertThat(run("free --mebi", out).get("rows").get(0).get("Bytes").asLong()).isEqualTo(2048L * 1024 * 1024);
        assertThat(run("free -s 2 -m", out).get("rows").get(0).get("Bytes").asLong()).as("other options do not confuse it").isEqualTo(2048L * 1024 * 1024);
        assertThat(run("free -m -b", out).get("rows").get(0).get("Bytes").asLong()).as("the last unit wins").isEqualTo(2048L);
    }

    @Test
    void freeHumanReadableUsesTheSuffixesNotTheUnitFlag() {
        JsonNode ds = run("free -h", """
                               total        used        free      shared  buff/cache   available
                Mem:            15Gi       4.7Gi       2.1Gi       312Mi       8.9Gi        10Gi
                Swap:          2.0Gi          0B       2.0Gi
                """);
        assertThat(ds).isNotNull();
        assertThat(ds.get("rows").get(0).get("Bytes").asLong()).isEqualTo(15L * 1024 * 1024 * 1024);
        assertThat(ds.get("rows").get(1).get("Bytes").asDouble()).isCloseTo(4.7 * 1024 * 1024 * 1024, org.assertj.core.data.Offset.offset(1.0));
        assertThat(ds.get("rows").get(3).get("Bytes").asLong()).isEqualTo(312L * 1024 * 1024);
        assertThat(run("free -h", "               total        used        free      shared  buff/cache   available\nMem:     15872  4821  2210   312   9120   10501\n"))
                .as("numbers without suffixes are not what -h prints").isNotNull(); // read as bytes: still honest
    }

    @Test
    void freeWithoutAMemoryLineIsLeftAsText() {
        assertThat(run("free", "               total        used        free\nSwap: 1 2 3\n")).isNull();
        assertThat(run("free", "               total        used        free      shared  buff/cache   available\nMem: 1 2\n")).as("a short line: nothing invented").isNull();
        assertThat(run("free", "total used\nMem: x y\n")).isNull();
    }

    // ---------------------------------------------------------------- du

    private static final String DU = "4.0K\t./src/b\n1.5M\t./src/a dir\n2.0M\t./src\n12K\t./docs\n2.1M\t.\n";

    @Test
    void duNestsPathsLargestFirstWithShares() {
        JsonNode ds = run("du -h", DU);
        assertThat(ds).isNotNull();
        assertThat(ds.get("kind").asString()).isEqualTo("tree");
        JsonNode root = ds.get("roots").get(0);
        assertThat(ds.get("roots").size()).isEqualTo(1);
        assertThat(root.get("label").asString()).isEqualTo(".");
        assertThat(root.get("detail").asString()).isEqualTo("2.1 MiB");
        assertThat(root.get("share").asDouble()).isEqualTo(1.0);
        JsonNode src = root.get("children").get(0);
        assertThat(src.get("label").asString()).isEqualTo("src");
        assertThat(root.get("children").get(1).get("label").asString()).isEqualTo("docs");
        assertThat(src.get("children").get(0).get("label").asString()).as("a path with a space stays whole").isEqualTo("a dir");
        assertThat(src.get("children").get(0).get("share").asDouble()).as("next to the largest path, not its parent").isCloseTo(1.5 / 2.1, org.assertj.core.data.Offset.offset(0.001));
    }

    @Test
    void duWithoutHReadsKibibyteBlocksAndMFlagMebibytes() {
        assertThat(run("du -s *", "8\ta\n4\tb\n").get("roots").get(0).get("detail").asString()).isEqualTo("8.0 KiB");
        assertThat(run("du -sm *", "8\ta\n").get("roots").get(0).get("detail").asString()).isEqualTo("8.0 MiB");
        assertThat(run("du -sb *", "8\ta\n").get("roots").get(0).get("detail").asString()).isEqualTo("8 B");
    }

    @Test
    void duSeparateTopLevelPathsAndTotalRow() {
        JsonNode ds = run("du -shc a b", "1.0M\ta\n3.0M\tb\n4.0M\ttotal\n");
        assertThat(ds.get("roots")).extracting(r -> r.get("label").asString()).containsExactly("b", "a");
        assertThat(ds.get("roots").get(1).get("share").asDouble()).isCloseTo(1.0 / 3, org.assertj.core.data.Offset.offset(0.001));
    }

    @Test
    void duIsNestedWhateverTheOrderAndSkipsErrorLines() {
        JsonNode ds = run("du -h /var", "4.0K\t/var/a\ndu: cannot read directory '/var/x': Permission denied\n8.0K\t/var\n");
        assertThat(ds.get("roots").get(0).get("label").asString()).isEqualTo("/var");
        assertThat(ds.get("roots").get(0).get("children").size()).isEqualTo(1);
        JsonNode ok = run("du -h /var | sort -h", "4.0K\t/var/a\n8.0K\t/var\n");
        assertThat(ok.get("roots").get(0).get("children").get(0).get("label").asString()).isEqualTo("a");
    }

    @Test
    void aBigDuKeepsTheLargestPathsAndSumsTheRest() {
        StringBuilder out = new StringBuilder();
        long total = 0;
        for (int d = 0; d < 100; d++) {
            long dir = 0;
            for (int f = 0; f < 99; f++) { out.append(1 + f).append("\t./d").append(d).append("/f").append(f).append('\n'); dir += 1 + f; }
            out.append(dir).append("\t./d").append(d).append('\n');
            total += dir;
        }
        out.append(total).append("\t.\n");
        JsonNode ds = run("du -b", out.toString()); // 10,000 lines: more than the table's default limit
        assertThat(ds).as("a big directory still draws").isNotNull();
        int[] nodes = { 0 };
        countNodes(ds.get("roots"), nodes);
        assertThat(nodes[0]).isLessThanOrEqualTo(2000 + 200).isGreaterThan(1000);
        JsonNode root = ds.get("roots").get(0);
        assertThat(root.get("label").asString()).isEqualTo(".");
        assertThat(root.get("children").size()).as("every directory is larger than any file in it, so all 100 are kept").isEqualTo(100);
        JsonNode lastDir = root.get("children").get(99);
        JsonNode lastKid = lastDir.get("children").get(lastDir.get("children").size() - 1);
        assertThat(lastKid.get("label").asString()).as("what was left out is said, not dropped").endsWith("smaller items");
    }

    private static void countNodes(JsonNode list, int[] n) {
        for (JsonNode x : list) { n[0]++; countNodes(x.get("children"), n); }
    }

    @Test
    void duLeavesTheOutputsItCannotReadAsText() {
        assertThat(run("du --si -s a", "1.0M\ta\n")).isNull();
        assertThat(run("du -h --time a", "1.0M\t2024-01-01 10:00\ta\n")).isNull();
        assertThat(run("du -h", "not a size\tx\n")).isNull();
        assertThat(run("du -h", "4.0K\ta\n4.0K\ta\n")).as("a path listed twice").isNull();
    }

    // ---------------------------------------------------------------- lsblk

    @Test
    void lsblkJsonBecomesATreeIncludingNewerMountpointLists() {
        JsonNode ds = run("lsblk -J", """
                {"blockdevices": [
                  {"name":"nvme0n1","maj:min":"259:0","rm":false,"size":"1.8T","ro":false,"type":"disk","mountpoints": [null],
                   "children": [
                     {"name":"nvme0n1p1","size":"512M","type":"part","mountpoints": ["/boot/efi"]},
                     {"name":"nvme0n1p7","size":"1.5T","type":"part","mountpoints": ["/data", "/srv"]}
                   ]},
                  {"name":"sr0","size":"1024M","type":"rom","mountpoint":null}
                ]}
                """);
        assertThat(ds).isNotNull();
        assertThat(ds.get("kind").asString()).isEqualTo("tree");
        assertThat(ds.get("view").get("type").asString()).isEqualTo("tree");
        JsonNode roots = ds.get("roots");
        assertThat(roots.size()).isEqualTo(2);
        assertThat(roots.get(0).get("label").asString()).isEqualTo("nvme0n1");
        assertThat(roots.get(0).get("detail").asString()).isEqualTo("1.8T · disk");
        assertThat(roots.get(0).get("children").get(0).get("detail").asString()).isEqualTo("512M · /boot/efi · part");
        assertThat(roots.get(0).get("children").get(1).get("detail").asString()).isEqualTo("1.5T · /data, /srv · part");
        assertThat(roots.get(1).get("children").size()).isZero();
    }

    @Test
    void lsblkOlderMountpointKeyAlsoWorks() {
        JsonNode ds = run("lsblk --json", "{\"blockdevices\":[{\"name\":\"sda\",\"size\":\"100G\",\"mountpoint\":\"/\",\"type\":\"disk\"}]}");
        assertThat(ds.get("roots").get(0).get("detail").asString()).isEqualTo("100G · / · disk");
    }

    @Test
    void lsblkThatIsNotUsableJsonIsLeftAsText() {
        assertThat(run("lsblk", "NAME   MAJ:MIN RM  SIZE RO TYPE MOUNTPOINTS\nsda      8:0    0  100G  0 disk\n")).as("plain lsblk is a table, not JSON").isNull();
        assertThat(run("lsblk -J", "{ not json")).isNull();
        assertThat(run("lsblk -J", "{\"something\": []}")).isNull();
        assertThat(run("lsblk -J", "{\"blockdevices\": []}")).isNull();
        assertThat(run("lsblk -J", "{\"blockdevices\": [{\"size\":\"1G\"}]}")).as("an entry without a name").isNull();
    }

    // ---------------------------------------------------------------- ps

    @Test
    void psWithTheExpectedColumnsBecomesASortableTable() {
        JsonNode ds = run("ps -eo pid,user,rss,comm", """
                  PID USER       RSS COMMAND
                    1 root     12345 systemd
                  812 jallen  204800 firefox esr
                """);
        assertThat(ds).isNotNull();
        assertThat(ds.get("view").get("type").asString()).isEqualTo("table");
        assertThat(ds.get("sortable").asBoolean()).isTrue();
        assertThat(ds.get("labelColumn").asString()).isEqualTo("COMMAND");
        assertThat(ds.get("valueColumn").asString()).isEqualTo("RSS");
        assertThat(ds.get("rows").get(1).get("PID").asInt()).isEqualTo(812);
        assertThat(ds.get("rows").get(1).get("RSS").asLong()).as("KiB to bytes").isEqualTo(204800L * 1024);
        assertThat(ds.get("rows").get(1).get("COMMAND").asString()).isEqualTo("firefox esr");
        assertThat(ds.get("columns").get(2).get("unit").asString()).isEqualTo("bytes");
        assertThat(ds.get("columns").get(0).has("unit")).isFalse();
    }

    @Test
    void psInAnyOtherShapeIsLeftAsText() {
        assertThat(run("ps aux", "USER PID %CPU %MEM VSZ RSS TTY STAT START TIME COMMAND\nroot 1 0.0 0.1 1000 500 ? Ss 10:00 0:01 /sbin/init\n")).isNull();
        assertThat(run("ps -eo pid,user,rss,comm", "  PID USER       RSS COMMAND\n    x root     12345 systemd\n")).isNull();
        assertThat(run("ps -eo pid,user,rss,comm", "  PID USER       RSS COMMAND\n")).as("a header and nothing else").isNull();
    }

    // ---------------------------------------------------------------- ip

    private static final String IP = """
            [{"ifindex":1,"ifname":"lo","flags":["LOOPBACK","UP","LOWER_UP"],"mtu":65536,"operstate":"UNKNOWN","link_type":"loopback","address":"00:00:00:00:00:00",
              "addr_info":[{"family":"inet","local":"127.0.0.1","prefixlen":8},{"family":"inet6","local":"::1","prefixlen":128}]},
             {"ifindex":3,"ifname":"enp6s0","flags":["NO-CARRIER","BROADCAST","MULTICAST","UP"],"mtu":1500,"operstate":"DOWN","link_type":"ether","address":"34:5a:60:ba:9e:97","addr_info":[]}]
            """;

    @Test
    void ipJsonBecomesATableAndAMissingValueIsLeftEmptyNotInvented() {
        for (String cmd : new String[] { "ip -j addr", "ip -json addr show", "ip -4 -j a", "ip -j -4 link" }) {
            JsonNode ds = run(cmd, IP);
            assertThat(ds).as(cmd).isNotNull();
            assertThat(ds.get("adapter").asString()).isEqualTo("ip");
        }
        JsonNode ds = run("ip -j addr", IP);
        assertThat(ds.get("columns")).extracting(c -> c.get("name").asString()).containsExactly("Interface", "State", "MTU", "MAC", "Address");
        assertThat(ds.get("rows").get(0).get("Interface").asString()).isEqualTo("lo");
        assertThat(ds.get("rows").get(0).get("MTU").asInt()).isEqualTo(65536);
        assertThat(ds.get("rows").get(0).get("Address").asString()).as("the first address").isEqualTo("127.0.0.1");
        assertThat(ds.get("rows").get(1).get("Address").isNull()).as("no address: empty").isTrue();
        assertThat(ds.get("columns").get(2).get("type").asString()).isEqualTo("number");
        assertThat(ds.has("labelColumn")).as("no chart for this one").isFalse();
    }

    @Test
    void ipOutputOfAnotherShapeIsLeftAsText() {
        assertThat(run("ip addr", "1: lo: <LOOPBACK,UP> mtu 65536\n    inet 127.0.0.1/8 scope host lo\n")).as("no -j").isNull();
        assertThat(run("ip -j route", "[{\"dst\":\"default\",\"gateway\":\"10.0.0.1\",\"dev\":\"enp5s0\"}]")).as("JSON, but not interfaces").isNull();
        assertThat(run("ip -j addr", "{\"ifname\":\"lo\"}")).as("not a list").isNull();
        assertThat(run("ip -j addr", "[]")).isNull();
        assertThat(run("ip -j addr", "[1,2,3]")).isNull();
    }

    // ---------------------------------------------------------------- more commands, one at a time

    @Test
    void dfInodesBecomesBarsAndSkipsFilesystemsWithNoInodes() {
        JsonNode ds = run("df -i", "Filesystem Inodes IUsed IFree IUse% Mounted on\n/dev/sda1 1000 250 750 25% /\n/dev/sda2 0 0 0 - /boot/efi\ntmpfs 500 5 495 1% /run\n");
        assertThat(ds).isNotNull();
        assertThat(ds.get("adapter").asString()).isEqualTo("df-inodes");
        assertThat(ds.get("rows")).extracting(r -> r.get("Mounted").asString()).containsExactly("/", "/run");
        assertThat(ds.get("rows").get(0).get("IUsed").asInt()).isEqualTo(250);
        assertThat(run("df -ih", "Filesystem Inodes IUsed IFree IUse% Mounted on\n/dev/sda1 1.0K 250 750 25% /\n")).as("human inode counts").isNull();
        assertThat(run("df -h", DF).get("adapter").asString()).as("the capacity recipe is unaffected").isEqualTo("df");
    }

    @Test
    void findmntJsonBecomesATreeOfMounts() {
        JsonNode ds = run("findmnt -J", "{\"filesystems\":[{\"target\":\"/\",\"source\":\"/dev/sda1\",\"fstype\":\"ext4\",\"options\":\"rw\",\"children\":[{\"target\":\"/boot\",\"source\":\"/dev/sda2\",\"fstype\":\"vfat\",\"options\":\"rw\"}]}]}");
        assertThat(ds.get("kind").asString()).isEqualTo("tree");
        assertThat(ds.get("roots").get(0).get("detail").asString()).isEqualTo("/dev/sda1 · ext4");
        assertThat(ds.get("roots").get(0).get("children").get(0).get("label").asString()).isEqualTo("/boot");
        assertThat(run("findmnt", "TARGET SOURCE FSTYPE OPTIONS\n/ /dev/sda1 ext4 rw\n")).as("the plain table is not JSON").isNull();
    }

    @Test
    void lsofWhoAndWBecomeTables() {
        JsonNode l = run("lsof -i -n -P", "COMMAND  PID USER FD TYPE DEVICE SIZE/OFF NODE NAME\nsshd 812 root 3u IPv4 1234 0t0 TCP *:22 (LISTEN)\n");
        assertThat(l.get("adapter").asString()).isEqualTo("lsof");
        assertThat(l.get("rows").get(0).get("PID").asInt()).isEqualTo(812);
        assertThat(l.get("rows").get(0).get("NAME").asString()).isEqualTo("*:22 (LISTEN)");
        assertThat(run("lsof -i -F", "p812\n")).isNull();
        assertThat(run("lsof", "COMMAND PID USER FD TYPE DEVICE SIZE/OFF NODE NAME\n")).as("every open file, not the network ones").isNull();

        JsonNode who = run("who", "jallen   tty2         2026-12-15 07:34 (:0)\njallen   pts/1        2026-12-15 08:01\n");
        assertThat(who.get("rows").get(0).get("From").asString()).isEqualTo("(:0)");
        assertThat(who.get("rows").get(1).get("From").isNull()).isTrue();
        assertThat(run("who -b", " system boot  2026-12-15 07:30\n")).isNull();

        JsonNode w = run("w", " 23:31:00 up 11 days,  7:39,  2 users,  load average: 0.87, 0.52, 0.31\nUSER     TTY      FROM             LOGIN@   IDLE   JCPU   PCPU  WHAT\njallen   tty2     -                Tue07   11days  0.01s  0.01s /usr/libexec/gnome-session-binary --session=ubuntu\n");
        assertThat(w.get("rows").get(0).get("WHAT").asString()).isEqualTo("/usr/libexec/gnome-session-binary --session=ubuntu");
        assertThat(run("w -h", "jallen tty2 - Tue07 1 0 0 bash\n")).isNull();
    }

    @Test
    void swaponShowAndGitLogOnelineBecomeTables() {
        JsonNode swap = run("swapon --show", "NAME      TYPE      SIZE   USED PRIO\n/dev/sda2 partition   2G 512.5M   -2\n/swapfile file        4G     0B   -3\n");
        assertThat(swap.get("adapter").asString()).isEqualTo("swapon");
        assertThat(swap.get("rows").get(0).get("SIZE").asLong()).isEqualTo(2L * 1024 * 1024 * 1024);
        assertThat(swap.get("rows").get(0).get("USED").asLong()).isEqualTo(Math.round(512.5 * 1024 * 1024));
        assertThat(swap.get("rows").get(1).get("PRIO").asInt()).isEqualTo(-3);
        assertThat(run("swapon --show --bytes", "NAME TYPE SIZE USED PRIO\n/s file 4096 0 -2\n")).as("plain numbers are not the human sizes read here").isNull();
        assertThat(run("swapon", "NAME TYPE SIZE USED PRIO\n/s file 4G 0B -2\n")).as("without --show the output is another format").isNull();

        JsonNode log = run("git log --oneline -n 3", "a1b2c3d (HEAD -> main, origin/main) Fix the thing: it broke\n0f9e8d7 Add   spaced   subject\n");
        assertThat(log.get("rows").get(0).get("Commit").asString()).isEqualTo("a1b2c3d");
        assertThat(log.get("rows").get(0).get("Subject").asString()).isEqualTo("(HEAD -> main, origin/main) Fix the thing: it broke");
        assertThat(run("git log --oneline --graph", "* a1b2c3d x\n")).isNull();
        assertThat(run("git log", "commit a1b2c3d4e5f6\nAuthor: x\n")).as("the long form").isNull();
    }

    private static final String IOSTAT_DEVICES = "Device            r/s     rkB/s   rrqm/s  %rrqm r_await rareq-sz     w/s     wkB/s   wrqm/s  %wrqm w_await wareq-sz  aqu-sz  %util\n"
            + "nvme0n1          5.00    120.50     0.00   0.00    0.20    24.10    1.20     30.00     2.00  62.50    1.10    25.00    0.01   1.60\n"
            + "sda              0.10      2.00     0.00   0.00    0.50    20.00    0.00      0.00     0.00   0.00    0.00     0.00    0.00  97.30\n";

    @Test
    void iostatExtendedBecomesBarsOfUtilisationWithAndWithoutTheCpuSummary() {
        String head = "Linux 6.1.0 (host) \t12/18/2024 \t_x86_64_\t(8 CPU)\n\n";
        JsonNode full = run("iostat -x", head + "avg-cpu:  %user   %nice %system %iowait  %steal   %idle\n           3.10    0.00    1.20    0.10    0.00   95.60\n\n" + IOSTAT_DEVICES);
        assertThat(full.get("adapter").asString()).isEqualTo("iostat");
        assertThat(full.get("rows")).extracting(r -> r.get("Device").asString()).containsExactly("nvme0n1", "sda");
        assertThat(full.get("rows").get(0).get("rkB/s").asDouble()).isEqualTo(120.5);
        assertThat(full.get("rows").get(1).get("%util").asDouble()).isEqualTo(97.3);
        assertThat(full.get("view").get("type").asString()).isEqualTo("bars");
        JsonNode devices = run("iostat -dx", head + IOSTAT_DEVICES);
        assertThat(devices.get("adapter").asString()).isEqualTo("iostat-devices");
        assertThat(devices.get("rows").size()).isEqualTo(2);
        assertThat(run("iostat", head + "Device tps kB_read/s\nsda 1.0 2.0\n")).as("without -x there is no utilisation to draw").isNull();
        assertThat(run("iostat -x 1 2", head + "avg-cpu: %user\n 1.0\n\n" + IOSTAT_DEVICES + "\n" + IOSTAT_DEVICES)).as("repeated reports").isNull();
    }

    // ---------------------------------------------------------------- the extract step: uptime, crontab, git diff --stat, systemctl

    @Test
    void uptimeBecomesBarsOfLoadAverage() {
        JsonNode ds = run("uptime", " 23:31:00 up 11 days,  7:39,  2 users,  load average: 0.87, 0.52, 0.31\n");
        assertThat(ds.get("adapter").asString()).isEqualTo("load");
        assertThat(ds.get("rows")).extracting(r -> r.get("Period").asString()).containsExactly("1 minute", "5 minutes", "15 minutes");
        assertThat(ds.get("rows").get(0).get("Load").asDouble()).isEqualTo(0.87);
        assertThat(run("uptime", " 10:00:00 up 1 min,  1 user,  load average: 0,87, 0,52, 0,31\n")).as("a decimal comma is ambiguous: nothing is guessed").isNull();
        assertThat(run("uptime -p", "up 11 days, 7 hours, 39 minutes\n")).isNull();
    }

    @Test
    void crontabListBecomesATableOfScheduleAndCommand() {
        JsonNode c = run("crontab -l", "# Edit this file\nSHELL=/bin/bash\nMAILTO=\"a b c d e f\"\n# m h  dom mon dow   command\n*/5 * * * * /usr/bin/backup --fast\n@reboot /usr/local/bin/start\n0 3 * * 1 echo \"weekly\"\n");
        assertThat(c.get("rows")).extracting(r -> r.get("Schedule").asString()).containsExactly("*/5 * * * *", "@reboot", "0 3 * * 1");
        assertThat(c.get("rows")).extracting(r -> r.get("Command").asString()).containsExactly("/usr/bin/backup --fast", "/usr/local/bin/start", "echo \"weekly\"");
        assertThat(run("crontab -l", "# only comments\n")).isNull();
        assertThat(run("crontab -e", "*/5 * * * * x\n")).isNull();
    }

    @Test
    void gitDiffStatBecomesBarsOfChangedLines() {
        JsonNode d = run("git diff --stat", " src/main/Steps.java        | 120 ++++++++++++++++---\n README.md | 4 ++--\n image.png | Bin 0 -> 1234 bytes\n .../deep/path/File.java |   3 +++\n 4 files changed, 100 insertions(+), 27 deletions(-)\n");
        assertThat(d.get("adapter").asString()).isEqualTo("git-diff-stat");
        assertThat(d.get("rows")).extracting(r -> r.get("File").asString()).containsExactly("src/main/Steps.java", "README.md", ".../deep/path/File.java");
        assertThat(d.get("rows").get(0).get("Changes").asInt()).isEqualTo(120);
        assertThat(run("git diff", "diff --git a/x b/x\n--- a/x\n+++ b/x\n").get("adapter").asString()).as("the patch itself is the document recipe's").isEqualTo("git-diff");
        assertThat(run("git diff --numstat", "3\t1\tx\n")).isNull();
    }

    @Test
    void systemctlListUnitsBecomesATableWithOrWithoutTheFailedBullet() {
        String out = "  UNIT                 LOAD   ACTIVE SUB     DESCRIPTION\n"
                + "  cron.service         loaded active running Regular background program processing daemon\n"
                + "\u25cf apt-daily.service    loaded failed failed  Daily apt download activities\n"
                + "  basic.target         loaded active active  Basic System\n\n"
                + "LOAD   = Reflects whether the unit definition was properly loaded.\nACTIVE = The high-level unit activation state.\n3 loaded units listed.\n";
        JsonNode ds = run("systemctl list-units", out);
        assertThat(ds.get("adapter").asString()).isEqualTo("systemctl");
        assertThat(ds.get("rows")).extracting(r -> r.get("Unit").asString()).containsExactly("cron.service", "apt-daily.service", "basic.target");
        assertThat(ds.get("rows").get(1).get("Active").asString()).isEqualTo("failed");
        assertThat(ds.get("rows").get(0).get("Description").asString()).startsWith("Regular background");
        assertThat(run("systemctl --failed", "  apt-daily.service loaded failed failed Daily apt\n")).isNotNull();
        assertThat(run("systemctl list-unit-files", "UNIT FILE STATE PRESET\ncron.service enabled enabled\n")).isNull();
        assertThat(run("systemctl status cron", "\u25cf cron.service - Regular background\n   Loaded: loaded\n")).isNull();
    }

    @Test
    void journalctlJsonBecomesATableWithReadableTimes() {
        String out = "{\"__REALTIME_TIMESTAMP\":\"1734517145678901\",\"PRIORITY\":\"6\",\"_SYSTEMD_UNIT\":\"cron.service\",\"SYSLOG_IDENTIFIER\":\"CRON\",\"MESSAGE\":\"job started\"}\n"
                + "{\"__REALTIME_TIMESTAMP\":\"1734517146000000\",\"PRIORITY\":\"3\",\"SYSLOG_IDENTIFIER\":\"kernel\",\"MESSAGE\":[104,105]}\n";
        JsonNode ds = run("journalctl -o json -n 2", out);
        assertThat(ds.get("adapter").asString()).isEqualTo("journalctl");
        assertThat(ds.get("rows").get(0).get("Time").asString()).isEqualTo("2024-12-18 10:19:05");
        assertThat(ds.get("columns").get(0).get("type").asString()).isEqualTo("string");
        assertThat(ds.get("rows").get(0).get("Priority").asInt()).isEqualTo(6);
        assertThat(ds.get("rows").get(1).get("Unit").isNull()).as("an entry without a unit").isTrue();
        assertThat(ds.get("rows").get(1).get("Message").isNull()).as("a binary message is not shown as text").isTrue();
        assertThat(run("journalctl --output=json -u cron", out)).isNotNull();
        assertThat(run("journalctl -n 2", "Dec 18 10:19:05 host CRON[1]: job started\n")).isNull();
        assertThat(run("journalctl -o json", "{\"x\":1}\nnot json\n")).isNull();
    }

    @Test
    void dockerPsStatsAndImagesReadTheirAlignedColumns() {
        JsonNode ps = run("docker ps", "CONTAINER ID   IMAGE      COMMAND       CREATED          STATUS          PORTS                  NAMES\n"
                + "0f19ebd6f623   alpine:3   \"sleep 300\"   23 seconds ago   Up 23 seconds                          web one\n"
                + "aa11bb22cc33   nginx      \"nginx -g 'daemon off;'\"   2 hours ago   Up 2 hours   0.0.0.0:80->80/tcp, :::80->80/tcp   proxy\n");
        assertThat(ps.get("adapter").asString()).isEqualTo("docker-ps");
        assertThat(ps.get("rows").get(0).get("COMMAND").asString()).isEqualTo("\"sleep 300\"");
        assertThat(ps.get("rows").get(0).get("PORTS").isNull()).isTrue();
        assertThat(ps.get("rows").get(0).get("NAMES").asString()).as("a name with a space stays whole").isEqualTo("web one");
        assertThat(run("docker ps -q", "0f19ebd6f623\n")).isNull();
        assertThat(run("docker ps --format json", "{\"ID\":\"x\"}\n")).isNull();

        JsonNode stats = run("docker stats --no-stream", "CONTAINER ID   NAME                 CPU %     MEM USAGE / LIMIT   MEM %     NET I/O         BLOCK I/O   PIDS\n"
                + "0f19ebd6f623   shellogue-viz-test   0.07%     352KiB / 123.2GiB   12.50%    4.34kB / 126B   0B / 0B     1\n");
        assertThat(stats.get("adapter").asString()).isEqualTo("docker-stats");
        assertThat(stats.get("rows").get(0).get("CPU %").asDouble()).isEqualTo(0.07);
        assertThat(stats.get("rows").get(0).get("MEM %").asDouble()).isEqualTo(12.5);
        assertThat(stats.get("rows").get(0).get("MEM USAGE / LIMIT").asString()).isEqualTo("352KiB / 123.2GiB");
        assertThat(run("docker stats", "CONTAINER ID   NAME   CPU %   MEM USAGE / LIMIT   MEM %\n")).as("without --no-stream it never ends").isNull();

        assertThat(run("docker images", "REPOSITORY   TAG       IMAGE ID       CREATED       SIZE\nalpine       3         d529dd0c6e55   3 weeks ago   8.42MB\n").get("rows").get(0).get("REPOSITORY").asString()).isEqualTo("alpine");
        assertThat(run("docker images", "IMAGE         ID             DISK USAGE   CONTENT SIZE   EXTRA\nalpine:3      d529dd0c6e55       8.42MB             0B   U\n").get("rows").get(0).get("IMAGE").asString()).isEqualTo("alpine:3");
    }

    @Test
    void anAlignedTableNeedsItsHeaderAndKeepsEveryColumn() {
        assertThatThrownBy(() -> Recipe.parse("{\"id\":\"x\",\"title\":\"x\",\"match\":{\"command\":\"^x\"},\"steps\":[{\"table\":{\"delimiter\":\"columns\",\"header\":false,\"columns\":[\"a\"]}}],\"view\":{\"type\":\"table\"}}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("header");
    }

    @Test
    void gitDiffBecomesADocumentWithAHeadingAndColouredLinesPerFile() {
        String diff = "diff --git a/src/A.java b/src/A.java\nindex 111..222 100644\n--- a/src/A.java\n+++ b/src/A.java\n@@ -1,3 +1,4 @@\n keep\n-old line\n+new line\n+another\n"
                + "diff --git a/img.png b/img.png\nindex 333..444 100644\nBinary files a/img.png and b/img.png differ\n";
        JsonNode ds = run("git diff HEAD~1", diff);
        assertThat(ds.get("kind").asString()).isEqualTo("document");
        JsonNode blocks = ds.get("blocks");
        assertThat(blocks.size()).isEqualTo(4);
        assertThat(blocks.get(0).get("t").asString()).isEqualTo("h");
        assertThat(blocks.get(0).get("c").get(0).get("s").asString()).isEqualTo("src/A.java");
        assertThat(blocks.get(0).get("c").get(1).get("s").asString()).contains("+2").contains("\u22121");
        assertThat(blocks.get(1).get("lang").asString()).isEqualTo("diff");
        assertThat(blocks.get(1).get("text").asString()).startsWith("index 111..222").contains("+new line").doesNotContain("diff --git");
        assertThat(blocks.get(2).get("c").get(0).get("s").asString()).isEqualTo("img.png");
        assertThat(blocks.get(3).get("text").asString()).contains("Binary files");
        assertThat(run("git diff --stat", " a | 1 +\n").get("adapter").asString()).as("the stat form is the bar recipe's").isEqualTo("git-diff-stat");
        assertThat(run("git diff", "warning: something\ndiff --git a/x b/x\n")).as("the output must begin with the diff").isNull();
        assertThat(run("git diff --name-only", "x\n")).isNull();
    }

    @Test
    void pingBecomesLinesOfRoundTripTimeInMilliseconds() {
        String out = "PING example.com (93.184.216.34) 56(84) bytes of data.\n64 bytes from 93.184.216.34: icmp_seq=1 ttl=56 time=12.4 ms\n64 bytes from 93.184.216.34: icmp_seq=2 ttl=56 time=13 ms\n"
                + "64 bytes from 93.184.216.34: icmp_seq=4 ttl=56 time=11.9 ms\n\n--- example.com ping statistics ---\n4 packets transmitted, 3 received, 25% packet loss, time 3004ms\n";
        JsonNode ds = run("ping -c 4 example.com", out);
        assertThat(ds.get("adapter").asString()).isEqualTo("ping");
        assertThat(ds.get("view").get("unit").asString()).isEqualTo("ms");
        assertThat(ds.get("rows")).extracting(r -> r.get("Sequence").asInt()).as("a lost reply leaves a gap in the sequence").containsExactly(1, 2, 4);
        assertThat(ds.get("rows").get(0).get("Time").asDouble()).isEqualTo(12.4);
        assertThat(ds.get("columns").get(1).get("unit").asString()).isEqualTo("ms");
        assertThat(run("ping example.com", out)).as("without a count it never ends").isNull();
        assertThat(run("ping -c 1 nowhere.invalid", "ping: nowhere.invalid: Name or service not known\n")).isNull();
    }

    @Test
    void topSnapshotBecomesATableWithMixedMemoryUnitsRead() {
        String out = "top - 23:50:17 up 11 days,  7:59,  2 users,  load average: 0.12, 0.51, 0.57\nTasks: 668 total,   1 running, 667 sleeping,   0 stopped,   0 zombie\n"
                + "%Cpu(s):  0.0 us,  0.3 sy,  0.0 ni, 99.4 id,  0.3 wa,  0.0 hi,  0.0 si,  0.0 st \nMiB Mem : 126201.0 total,  12482.9 free,  15059.4 used,  99935.0 buff/cache     \n"
                + "MiB Swap:  95367.0 total,  95365.2 free,      1.8 used. 111141.7 avail Mem \n\n"
                + "    PID USER      PR  NI    VIRT    RES    SHR S  %CPU  %MEM     TIME+ COMMAND\n"
                + "   4242 jallen    20   0   37.9g   3.3g  21020 S  12.5   2.6   1:23.45 Web Content\n"
                + "      1 root      20   0   25400  16748  10864 S   0.0   0.0   0:46.02 systemd\n"
                + "      4 root       0 -20       0      0      0 I   0.0   0.0   0:00.00 kworker+\n";
        JsonNode ds = run("top -b -n 1", out);
        assertThat(ds.get("adapter").asString()).isEqualTo("top");
        assertThat(ds.get("rows")).extracting(r -> r.get("COMMAND").asString()).containsExactly("Web Content", "systemd", "kworker+");
        assertThat(ds.get("rows").get(0).get("VIRT").asDouble()).as("37.9g").isCloseTo(37.9 * 1024 * 1024 * 1024, org.assertj.core.data.Offset.offset(2.0));
        assertThat(ds.get("rows").get(0).get("SHR").asLong()).as("a bare number is KiB").isEqualTo(21020L * 1024);
        assertThat(ds.get("rows").get(1).get("RES").asLong()).isEqualTo(16748L * 1024);
        assertThat(ds.get("rows").get(0).get("%CPU").asDouble()).isEqualTo(12.5);
        assertThat(ds.get("rows").get(2).get("NI").asString()).isEqualTo("-20");
        assertThat(run("top -bn1", out)).as("bundled flags").isNotNull();
        assertThat(run("top -b", out)).as("it would not end").isNull();
        assertThat(run("top -b -n 1 -1", out)).isNull();
        assertThat(run("top -b -n 1 -e m", out)).as("another memory unit").isNull();
    }

    @Test
    void topWithItsOwnColumnsAndAHiddenSummaryStillDraws() {
        // Output from a top whose columns were chosen with its own configuration: no USER and no COMMAND.
        String out = "top - 09:52:30 up 8 days, 14:31,  2 users,  load average: 0.06, 0.17, 0.24\nTasks: 565 total,   1 running, 564 sleeping,   0 stopped,   0 zombie\n"
                + "%Cpu(s):  0.0 us,  0.3 sy,  0.0 ni, 99.7 id,  0.0 wa,  0.0 hi,  0.0 si,  0.0 st \nKiB Mem : 13177872+total, 96310792 free,  3998244 used, 32767740 buff/cache     \n"
                + "KiB Swap: 31250428 total, 31215660 free,    34768 used. 12778048+avail Mem \n\n"
                + "    PID    PPID     TIME+  %CPU  %MEM  PR  NI S    VIRT   SWAP    RES   UID\n"
                + "2725093 2721178   0:00.02   9.1   0.0  20   0 R   10396      0   5236  1002\n"
                + "      1       0   0:46.02   0.0   0.1  20   0 S   25400      0  16748     0\n";
        JsonNode ds = run("top -b -n 1", out);
        assertThat(ds.get("adapter").asString()).isEqualTo("top-columns");
        assertThat(ds.get("rows")).hasSize(2);
        assertThat(ds.get("rows").get(0).get("PID").asLong()).isEqualTo(2725093L);
        assertThat(ds.get("rows").get(0).get("RES").asLong()).isEqualTo(5236L * 1024);
        assertThat(ds.get("rows").get(0).get("%CPU").asDouble()).isEqualTo(9.1);
        assertThat(ds.get("rows").get(0).get("TIME+").asString()).isEqualTo("0:00.02");
        assertThat(ds.get("labelColumn").asString()).isEqualTo("PID");

        // With the summary lines switched off, the header is the first line after the title, and is still found.
        String bare = "top - 09:52:30 up 8 days, 14:31,  2 users,  load average: 0.06, 0.17, 0.24\n\n"
                + "    PID USER      PR  NI    VIRT    RES    SHR S  %CPU  %MEM     TIME+ COMMAND\n"
                + "      1 root      20   0   25400  16748  10864 S   0.0   0.0   0:46.02 systemd\n";
        assertThat(run("top -b -n 1", bare).get("adapter").asString()).isEqualTo("top");

        // Output that has no header in its opening lines is still left as text.
        assertThat(run("top -b -n 1", "top - 09:52:30 up 1 day\nTasks: 1 total\nnothing else\n")).isNull();
    }

    @Test
    void anOptionalConvertColumnIsSkippedWhenAbsentButARequiredOneStillFails(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var recipe = "{\"id\":\"t\",\"match\":{\"command\":\"^t$\"},\"steps\":[{\"table\":{}},{\"convert\":{\"A\":\"int\",\"B?\":\"int\"}}],\"view\":{\"type\":\"table\"}}";
        java.nio.file.Files.writeString(dir.resolve("zz-t.json"), recipe);
        var v = new Visualiser(new RecipeRegistry(dir.toString()));
        assertThat(v.visualise("t", "A\n1\n")).as("B is optional").isNotNull();
        assertThat(v.visualise("t", "B\n1\n")).as("A is required").isNull();
    }

    @Test
    void aRecipeCanAskForTheWidthItsCommandIsRunWith() {
        assertThat(visual.environmentFor("top -b -n 1")).containsExactly(java.util.Map.entry("COLUMNS", "512"));
        assertThat(visual.environmentFor("top -bn1 -w 200")).as("a width the user gave still wins, because COLUMNS is only a default").containsEntry("COLUMNS", "512");
        assertThat(visual.environmentFor("df -h")).isEmpty();
        assertThat(visual.environmentFor("COLUMNS=80 top -b -n 1")).as("the user chose a width: left alone").isEmpty();
        assertThat(visual.environmentFor("top")).as("not a snapshot, so no recipe").isEmpty();
        assertThat(visual.environmentFor(null)).isEmpty();
        assertThat(Visualiser.withEnvironment("top -b -n 1 | head -3", visual.environmentFor("top -b -n 1 | head -3"))).isEqualTo("COLUMNS=512 top -b -n 1 | head -3");
        assertThat(Visualiser.withEnvironment("df -h", java.util.Map.of())).isEqualTo("df -h");
    }

    @Test
    void aRecipeMayOnlySetAPlainWidth() {
        String head = "{\"id\":\"t\",\"match\":{\"command\":\"^t$\"},\"steps\":[{\"table\":{}}],\"view\":{\"type\":\"table\"},";
        assertThat(Recipe.parse(head + "\"env\":{\"COLUMNS\":\"300\"}}").env()).containsEntry("COLUMNS", "300");
        for (String bad : new String[] { "{\"PATH\":\"/tmp\"}", "{\"LD_PRELOAD\":\"x\"}", "{\"COLUMNS\":\"10\"}", "{\"COLUMNS\":\"5000\"}", "{\"COLUMNS\":\"1; rm -rf /\"}", "{\"COLUMNS\":\"$(id)\"}", "[\"COLUMNS\"]" }) {
            assertThatThrownBy(() -> Recipe.parse(head + "\"env\":" + bad + "}")).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ---------------------------------------------------------------- ls, ss, pstree, vmstat

    @Test
    void lsLongBecomesBarsOfFileSizesWithoutDirectories() {
        String out = "total 28\n-rw-r--r-- 1 jallen jallen 12288 Dec 18 10:00 big file.bin\n-rw-r--r-- 1 jallen jallen   120 Dec 18 10:00 a.txt\n"
                + "drwxr-xr-x 2 jallen jallen  4096 Dec 18 09:00 dir\nlrwxrwxrwx 1 jallen jallen     5 Dec 17  2023 link -> a.txt\n";
        JsonNode ds = run("ls -lS", out);
        assertThat(ds).isNotNull();
        assertThat(ds.get("view").get("type").asString()).isEqualTo("bars");
        assertThat(ds.get("view").get("colour").asString()).isEqualTo("scale");
        assertThat(ds.get("rows")).extracting(r -> r.get("Name").asString()).containsExactly("big file.bin", "a.txt", "link -> a.txt");
        assertThat(ds.get("rows").get(0).get("Size").asLong()).isEqualTo(12288);
        assertThat(ds.get("columns").get(4).get("unit").asString()).isEqualTo("bytes");
        assertThat(run("ls -lah", "-rw-r--r-- 1 u g 12K Dec 18 10:00 x\n").get("rows").get(0).get("Size").asLong()).isEqualTo(12288);
    }

    @Test
    void lsLeavesAsTextWhatItWouldMisreadAsColumns() {
        String out = "total 4\n-rw-r--r-- 1 u g 12 Dec 18 10:00 x\n";
        assertThat(run("ls", out)).as("not the long form").isNull();
        assertThat(run("ls -lg", out)).as("no owner column").isNull();
        assertThat(run("ls -l --full-time", out)).isNull();
        assertThat(run("ls -li", "total 4\n123 -rw-r--r-- 1 u g 12 Dec 18 10:00 x\n")).isNull();
        assertThat(run("ls -l", "total 4\ndrwxr-xr-x 2 u g 4096 Dec 18 10:00 only-a-dir\n")).as("nothing to size").isNull();
        assertThat(run("ls -l /dev/sda", "brw-rw---- 1 root disk 8, 0 Dec 18 10:00 /dev/sda\n")).as("major, minor instead of a size").isNull();
    }

    @Test
    void ssWithAndWithoutTheNetidColumn() {
        JsonNode a = run("ss -tnp", "State  Recv-Q Send-Q Local Address:Port Peer Address:Port Process\nLISTEN 0 128 0.0.0.0:22 0.0.0.0:* users:((\"sshd\",pid=1,fd=3))\n");
        assertThat(a.get("adapter").asString()).isEqualTo("ss");
        JsonNode b = run("ss -tuln", "Netid State  Recv-Q Send-Q Local Address:Port Peer Address:Port Process\ntcp   LISTEN 0 128 0.0.0.0:22 0.0.0.0:*\nudp UNCONN 0 0 127.0.0.1:323 0.0.0.0:*\n");
        assertThat(b.get("adapter").asString()).isEqualTo("ss-netid");
        assertThat(b.get("rows").get(1).get("Netid").asString()).isEqualTo("udp");
        assertThat(b.get("rows").get(1).get("Local").asString()).isEqualTo("127.0.0.1:323");
    }

    @Test
    void pstreeBecomesATreeFromItsDrawing() {
        JsonNode ds = run("pstree", "systemd─┬─cron\n        ├─sshd───sshd───bash───pstree\n        └─nginx─┬─nginx\n                └─nginx\n");
        assertThat(ds).isNotNull();
        assertThat(ds.get("kind").asString()).isEqualTo("tree");
        JsonNode root = ds.get("roots").get(0);
        assertThat(root.get("label").asString()).isEqualTo("systemd");
        assertThat(root.get("children")).extracting(c -> c.get("label").asString()).containsExactly("cron", "sshd", "nginx");
        assertThat(root.get("children").get(1).get("children").get(0).get("children").get(0).get("children").get(0).get("label").asString()).isEqualTo("pstree");
        assertThat(root.get("children").get(2).get("children").size()).isEqualTo(2);
        assertThat(run("pstree -p", "init(1)───bash(2)\n").get("roots").get(0).get("children").get(0).get("label").asString()).isEqualTo("bash(2)");
    }

    @Test
    void pstreeInPlainCharactersReadsTheSame() {
        JsonNode ds = run("pstree", "systemd-+-systemd-journal\n        |-sshd---sshd---bash---pstree\n        `-nginx-+-nginx\n                `-nginx\n");
        assertThat(ds).isNotNull();
        JsonNode root = ds.get("roots").get(0);
        assertThat(root.get("children")).extracting(c -> c.get("label").asString()).containsExactly("systemd-journal", "sshd", "nginx");
        assertThat(root.get("children").get(1).get("children").get(0).get("children").get(0).get("children").get(0).get("label").asString()).isEqualTo("pstree");
        assertThat(root.get("children").get(2).get("children").size()).isEqualTo(2);
    }

    @Test
    void pstreeThatIsNotItsDrawingIsLeftAsText() {
        assertThat(run("pstree -a", "systemd\n  |-cron\n")).isNull();
        assertThat(run("pstree", "systemd─┬─cron\n          └─sshd\n")).as("a branch that does not line up").isNull();
        assertThat(run("pstree", "bash\n")).as("one process is not a tree").isNull();
    }

    private static final String VMSTAT = """
            procs -----------memory---------- ---swap-- -----io---- -system-- ------cpu-----
             r  b   swpd   free   buff  cache   si   so    bi    bo   in   cs us sy id wa st
             1  0      0 3209020 123456 2345678    0    0     5    10  100  200  3  1 96  0  0
             0  0      0 3209000 123456 2345678    0    0     0     0   90  150  1  1 98  0  0
            """;

    @Test
    void vmstatBecomesLinesOfCpuTimeOverItsSamples() {
        JsonNode ds = run("vmstat 1 2", VMSTAT);
        assertThat(ds).isNotNull();
        assertThat(ds.get("view").get("type").asString()).isEqualTo("lines");
        assertThat(ds.get("view").get("series")).extracting(JsonNode::asString).containsExactly("us", "sy", "wa", "st");
        assertThat(ds.get("defaultView").asString()).isEqualTo("chart");
        assertThat(ds.get("rows").size()).isEqualTo(2);
        assertThat(ds.get("rows").get(0).get("us").asInt()).isEqualTo(3);
        assertThat(ds.get("rows").get(0).get("free").asLong()).isEqualTo(3209020L);
        assertThat(run("vmstat -a", VMSTAT.replace("buff  cache", "inact active"))).as("other memory columns still read").isNotNull();
        assertThat(run("vmstat -s", "      2048 K total memory\n")).isNull();
        assertThat(run("vmstat -t 1 2", VMSTAT)).as("timestamp column").isNull();
    }

    // ---------------------------------------------------------------- the worked example in docs/visualisation-recipes.md

    @Test
    void theWorkedExampleInTheDocsWorks() throws Exception {
        String recipe = java.nio.file.Files.readString(java.nio.file.Path.of("docs/examples/ss.json"));
        Recipe ss = Recipe.parse(recipe);
        String out = """
                State   Recv-Q  Send-Q   Local Address:Port    Peer Address:Port  Process
                LISTEN  0       128            0.0.0.0:22           0.0.0.0:*      users:(("sshd",pid=812,fd=3))
                ESTAB   0       0           10.0.0.138:22         10.0.0.1:51234
                """;
        JsonNode ds = ss.run("ss -tnp", out);
        assertThat(ds).isNotNull();
        assertThat(ds.get("rows").size()).isEqualTo(2);
        assertThat(ds.get("rows").get(0).get("Local").asString()).isEqualTo("0.0.0.0:22");
        assertThat(ds.get("rows").get(0).get("Recv-Q").asInt()).isZero();
        assertThat(ds.get("rows").get(0).get("Process").asString()).startsWith("users:");
        assertThat(ds.get("rows").get(1).get("Process").isNull()).isTrue();
        assertThat(ss.run("ss -tnp", "Netid State Recv-Q\n")).isNull();
    }

    // ---------------------------------------------------------------- general

    @Test
    void outputIsSanitisedBeforeItIsParsedAndCommandsWithoutARecipeGetNothing() {
        assertThat(run("df -h", "\u001b[1m" + DF.replace("\n", "\r\n") + "\u001b[0m")).as("colour codes and CRLF").isNotNull();
        assertThat(run("ls -l", "total 0\n")).isNull();
        assertThat(run("echo hi", "hi\n")).isNull();
        assertThat(run("df -h", "")).isNull();
        assertThat(run("df -h", "   \n\n")).isNull();
        assertThat(visual.visualise(null, DF)).isNull();
        assertThat(visual.visualise("df", null)).isNull();
    }

    @Test
    void aCommandIsMatchedAtItsStartNotAnywhere() {
        assertThat(run("echo df -h", DF)).isNull();
        assertThat(run("dfx", DF)).isNull();
        assertThat(run("  df -h  ", DF)).as("surrounding space").isNotNull();
    }

    @Test
    void hugeOutputIsNotParsed() {
        String big = DF + "overlay 24G 2.0G 21G 9% /x\n".repeat(60_000);
        assertThat(big.length()).isGreaterThan(Visualiser.MAX_OUTPUT);
        assertThat(visual.visualise("df -h", big)).isNull();
    }

    @Test
    void tooManyRowsIsRefused() {
        String many = "  PID USER       RSS COMMAND\n" + "    1 root     1 init\n".repeat(Steps.MAX_ROWS + 1);
        assertThat(run("ps -eo pid,user,rss,comm", many)).isNull();
        String fine = "  PID USER       RSS COMMAND\n" + "    1 root     1 init\n".repeat(Steps.MAX_ROWS);
        assertThat(run("ps -eo pid,user,rss,comm", fine)).isNotNull();
    }

    // ---------------------------------------------------------------- recipes are checked when they load

    @Test
    void aBadRecipeIsRejectedWithAnExplanation() {
        String base = "{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[STEPS],\"view\":VIEW}";
        String table = "{\"table\":{\"columns\":[\"A\",\"B\"]}}";
        String view = "{\"type\":\"table\"}";
        assertThat(Recipe.parse(base.replace("STEPS", table).replace("VIEW", view)).id()).isEqualTo("t");

        assertBad(base.replace("STEPS", "{\"shell\":\"rm -rf /\"}").replace("VIEW", view), "unknown step \"shell\"");
        assertBad(base.replace("STEPS", "{\"table\":{\"columnz\":[\"A\"]}}").replace("VIEW", view), "unknown option \"columnz\"");
        assertBad(base.replace("STEPS", "{\"filter\":{\"column\":\"A\",\"matches\":\"(\"}}").replace("VIEW", view), "bad regular expression");
        assertBad(base.replace("STEPS", "{\"convert\":{\"A\":{\"as\":\"int\",\"times\":\"$nope\"}}}").replace("VIEW", view), "declared $variable");
        assertBad(base.replace("STEPS", "{\"convert\":{\"A\":\"banana\"}}").replace("VIEW", view), "unknown type \"banana\"");
        assertBad(base.replace("STEPS", "{\"table\":{\"header\":false}}").replace("VIEW", view), "must name the columns");
        assertBad(base.replace("STEPS", "{\"table\":{},\"json\":{}}").replace("VIEW", view), "does one thing");
        assertBad(base.replace("STEPS", "{\"when\":{\"var\":\"x\",\"is\":1},\"json\":true}").replace("VIEW", view), "undeclared variable");
        assertBad(base.replace("STEPS", table).replace("VIEW", "{\"type\":\"hologram\"}"), "unknown type \"hologram\"");
        assertBad(base.replace("STEPS", table).replace("VIEW", "{\"type\":\"bars\",\"label\":\"A\"}"), "missing \"value\"");
        assertBad(base.replace("STEPS", table).replace("VIEW", "{\"type\":\"table\",\"script\":\"alert(1)\"}"), "unknown option \"script\"");
        assertBad(base.replace("STEPS", "").replace("VIEW", view), "non-empty list");
        assertBad(base.replace("\"id\":\"t\"", "\"id\":\"Bad Id\"").replace("STEPS", table).replace("VIEW", view), "lower case");
        assertBad("{\"id\":\"t\",\"steps\":[],\"view\":{}}", "missing \"match\"");
        assertBad("[1,2", "not valid JSON");
        assertBad("{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[" + table + "],\"view\":" + view + ",\"onload\":\"x\"}", "unknown option \"onload\"");
    }

    private static void assertBad(String json, String reason) {
        assertThatThrownBy(() -> Recipe.parse(json)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(reason);
    }

    private static String withDefault(String view, String dflt) {
        return "{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[{\"table\":{\"columns\":[\"A\",\"B\"],\"header\":false}},{\"convert\":{\"B\":\"number\"}}],"
                + (dflt == null ? "" : "\"default\":\"" + dflt + "\",") + "\"view\":" + view + "}";
    }

    @Test
    void aRecipeCanSayWhichViewToOpenWith() {
        String bars = "{\"type\":\"bars\",\"label\":\"A\",\"value\":\"B\"}";
        assertThat(Recipe.parse(withDefault(bars, null)).run("t", "x 1\n").has("defaultView")).as("not set unless the recipe says").isFalse();
        assertThat(Recipe.parse(withDefault(bars, "table")).run("t", "x 1\n").get("defaultView").asString()).isEqualTo("table");
        assertThat(Recipe.parse(withDefault("{\"type\":\"table\",\"label\":\"A\",\"value\":\"B\"}", "chart")).run("t", "x 1\n").get("defaultView").asString()).isEqualTo("chart");
    }

    @Test
    void aDefaultViewThatCannotApplyIsRefusedWhenTheRecipeLoads() {
        String bars = "{\"type\":\"bars\",\"label\":\"A\",\"value\":\"B\"}";
        assertBad(withDefault(bars, "raw"), "\"default\" must be");
        assertBad(withDefault(bars, "tree"), "\"default\" must be");
        assertBad(withDefault("{\"type\":\"table\"}", "chart"), "needs the view to name a label and a value");
        assertBad(withDefault("{\"type\":\"tree\"}", "table"), "has one view");
        assertBad(withDefault("{\"type\":\"document\"}", "table"), "has one view");
    }

    @Test
    void aViewThatNamesAColumnThatIsNotThereMakesNoDataset() {
        Recipe r = Recipe.parse("{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[{\"table\":{\"columns\":[\"A\",\"B\"],\"header\":false}}],"
                + "\"view\":{\"type\":\"bars\",\"label\":\"A\",\"value\":\"Z\"}}");
        assertThat(r.run("t", "x y\n")).isNull();
        Recipe notNumeric = Recipe.parse("{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[{\"table\":{\"columns\":[\"A\",\"B\"],\"header\":false}}],"
                + "\"view\":{\"type\":\"bars\",\"label\":\"A\",\"value\":\"B\"}}");
        assertThat(notNumeric.run("t", "x y\n")).as("bars need numbers").isNull();
    }

    @Test
    void aRecipeThatWouldTakeForeverIsStopped() {
        // (a+)+$ against aaaa…! is the classic catastrophic pattern: exponential time without the guard.
        Recipe evil = Recipe.parse("{\"id\":\"evil\",\"match\":{\"command\":\"^evil\"},\"steps\":["
                + "{\"table\":{\"columns\":[\"A\"],\"header\":false}},"
                + "{\"filter\":{\"column\":\"A\",\"matches\":\"^(a+)+$\"}}],\"view\":{\"type\":\"table\"}}");
        long t0 = System.nanoTime();
        JsonNode ds = evil.run("evil", "a".repeat(60) + "!\n");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ds).isNull();
        assertThat(ms).as("stopped by the time limit, not run to completion").isLessThan(5_000);
    }

    @Test
    void siteRecipesCanReplaceShippedOnesAndBadOnesStopStartUp(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.writeString(dir.resolve("a-uptime.json"), "{\"id\":\"uptime\",\"match\":{\"command\":\"^uptime\"},\"steps\":[{\"table\":{\"columns\":[\"Time\",\"Up\"],\"header\":false}}],\"view\":{\"type\":\"table\"}}");
        java.nio.file.Files.writeString(dir.resolve("df.json"), "{\"id\":\"df\",\"match\":{\"command\":\"^df\"},\"steps\":[{\"table\":{\"columns\":[\"X\"],\"header\":false}}],\"view\":{\"type\":\"table\"}}");
        var registry = new RecipeRegistry(dir.toString());
        assertThat(registry.ids()).containsExactly(withUptimeFirst(SHIPPED));
        var v = new Visualiser(registry);
        assertThat(v.visualise("df -h", "hello\n").get("columns").get(0).get("name").asString()).as("the site df replaced the shipped one").isEqualTo("X");

        java.nio.file.Files.writeString(dir.resolve("zz-broken.json"), "{\"id\":\"broken\"}");
        assertThatThrownBy(() -> new RecipeRegistry(dir.toString())).isInstanceOf(IllegalStateException.class).hasMessageContaining("zz-broken.json").hasMessageContaining("missing");
    }

    /** The built-in recipes in the order they are tried (by file name): the one list to change when a recipe is added. */
    private static final String[] SHIPPED = { "df", "df-inodes", "free", "load", "swapon", "du", "lsblk", "findmnt", "ps", "top", "top-columns", "ss", "ss-netid", "pstree", "ls", "ip", "vmstat", "lsof", "who", "w", "crontab", "git-log", "iostat", "iostat-devices", "git-diff-stat", "markdown", "systemctl", "journalctl", "docker-ps", "docker-stats", "docker-images", "git-diff", "ping", "json-file", "csv-file", "tsv-file" };

    private static String[] withUptimeFirst(String[] ids) {
        String[] out = new String[ids.length + 1];
        out[0] = "uptime"; // the site directory in that test adds one called uptime, which sorts first
        System.arraycopy(ids, 0, out, 1, ids.length);
        return out;
    }

    @Test
    void theShippedRecipesAreTheOnesWeDocument() {
        assertThat(new RecipeRegistry("").ids()).containsExactly(SHIPPED);
    }
}
