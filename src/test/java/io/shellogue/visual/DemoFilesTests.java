package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The sample files in a demo machine's home folder must draw properly: they are what a visitor sees first. */
class DemoFilesTests {

    static final Path FILES = Path.of("demo-images", "files");
    final Visualiser visual = new Visualiser(new RecipeRegistry(""));

    private static String read(String name) throws IOException { return Files.readString(FILES.resolve(name), StandardCharsets.UTF_8); }

    private JsonNode cat(String name) throws IOException { return visual.visualise("cat " + name, OutputSanitizer.clean(read(name))); }

    @Test
    void theReadmeIsADocumentWithATableAndAnEmbeddedPicture() throws IOException {
        JsonNode ds = cat("README.md");
        assertThat(ds).isNotNull();
        assertThat(ds.get("kind").asString()).isEqualTo("document");
        int tables = 0, pictures = 0;
        for (JsonNode b : ds.get("blocks")) {
            if (b.get("t").asString().equals("table")) tables++;
            if (b.get("t").asString().equals("p")) for (JsonNode n : b.get("c")) if (n.get("t").asString().equals("img") && n.has("data")) pictures++;
        }
        assertThat(tables).isGreaterThanOrEqualTo(1);
        assertThat(pictures).as("the picture passes the image checks").isEqualTo(1);
        assertThat(read("README.md").length()).isLessThan(Markdown.MAX_CHARS);
    }

    @Test
    void theCsvIsARectangularTable() throws IOException {
        JsonNode ds = cat("servers.csv");
        assertThat(ds).isNotNull();
        assertThat(ds.get("columns").size()).isEqualTo(8);
        assertThat(ds.get("rows").size()).isEqualTo(10);
    }

    @Test
    void theJsonIsATree() throws IOException {
        new JsonMapper().readTree(read("metrics.json"));
        JsonNode ds = cat("metrics.json");
        assertThat(ds).isNotNull();
        assertThat(ds.get("kind").asString()).isEqualTo("tree");
    }

    @Test
    void dfOnADemoMachineGivesABarPerFilesystemWithAFullnessToLookAt() {
        String df = """
                Filesystem      Size  Used Avail Use% Mounted on
                overlay         1.4T  345G  948G  27% /
                tmpfs            64M     0   64M   0% /dev
                shm              64M     0   64M   0% /dev/shm
                tmpfs            64M     0   64M   0% /tmp
                /dev/nvme0n1p7  1.4T  345G  948G  27% /etc/hosts
                tmpfs            64M   36K   64M   1% /home/demo
                tmpfs            32M   29M  3.0M  91% /opt/backups
                tmpfs            48M   18M   30M  38% /srv/data
                tmpfs            16M   13M  3.0M  82% /var/log
                """;
        JsonNode ds = visual.visualise("df -hl", OutputSanitizer.clean(df));
        assertThat(ds).isNotNull();
        assertThat(ds.get("rows").size()).isEqualTo(9);
    }
}
