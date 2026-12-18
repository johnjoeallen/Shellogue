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
        assertThat(run("df -i", "Filesystem      Inodes IUsed   IFree IUse% Mounted on\noverlay        1000000 50000  950000    5% /\n")).as("inodes are not sizes").isNull();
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
        assertThat(root.get("detail").asString()).isEqualTo("2.1 MiB · 100%");
        assertThat(root.get("share").asDouble()).isEqualTo(1.0);
        JsonNode src = root.get("children").get(0);
        assertThat(src.get("label").asString()).isEqualTo("src");
        assertThat(root.get("children").get(1).get("label").asString()).isEqualTo("docs");
        assertThat(src.get("children").get(0).get("label").asString()).as("a path with a space stays whole").isEqualTo("a dir");
        assertThat(src.get("children").get(0).get("share").asDouble()).as("next to the largest path, not its parent").isCloseTo(1.5 / 2.1, org.assertj.core.data.Offset.offset(0.001));
    }

    @Test
    void duWithoutHReadsKibibyteBlocksAndMFlagMebibytes() {
        assertThat(run("du -s *", "8\ta\n4\tb\n").get("roots").get(0).get("detail").asString()).isEqualTo("8.0 KiB · 100%");
        assertThat(run("du -sm *", "8\ta\n").get("roots").get(0).get("detail").asString()).isEqualTo("8.0 MiB · 100%");
        assertThat(run("du -sb *", "8\ta\n").get("roots").get(0).get("detail").asString()).isEqualTo("8 B · 100%");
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
        assertThat(registry.ids()).containsExactly("uptime", "df", "free", "du", "lsblk", "ps", "ip", "markdown", "json-file", "csv-file", "tsv-file");
        var v = new Visualiser(registry);
        assertThat(v.visualise("df -h", "hello\n").get("columns").get(0).get("name").asString()).as("the site df replaced the shipped one").isEqualTo("X");

        java.nio.file.Files.writeString(dir.resolve("zz-broken.json"), "{\"id\":\"broken\"}");
        assertThatThrownBy(() -> new RecipeRegistry(dir.toString())).isInstanceOf(IllegalStateException.class).hasMessageContaining("zz-broken.json").hasMessageContaining("missing");
    }

    @Test
    void theShippedRecipesAreTheOnesWeDocument() {
        assertThat(new RecipeRegistry("").ids()).containsExactly("df", "free", "du", "lsblk", "ps", "ip", "markdown", "json-file", "csv-file", "tsv-file");
    }
}
