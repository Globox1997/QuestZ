package net.questz.storage;

import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.registry.RegistryOps;
import net.minecraft.resource.Resource;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.questz.QuestzMain;
import net.questz.book.Chapter;
import net.questz.book.Quest;
import net.questz.book.QuestBook;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Stream;

public class QuestStorage {

    public static final String PACK_FOLDER = "questz/chapter";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();
    private static final DateTimeFormatter BACKUP_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final List<String> HEADER_KEYS = List.of("title", "icon", "order", "background", "line_style");
    private static final String QUESTS_KEY = "quests";
    private static final String REMOVED_KEY = "removed";
    private static final String REMOVED_QUESTS_KEY = "removed_quests";
    private static final String MISSING_DEPENDENCY = " depends on missing quest ";

    public record LoadResult(QuestBook book, Map<String, Chapter> base, Map<String, Chapter> datapackBase, List<String> problems) {
    }

    public record ExportResult(int chapters, @Nullable Path backup) {
    }

    public static Path getChapterDirectory(MinecraftServer server) {
        return server.getSavePath(WorldSavePath.ROOT).resolve("questz").resolve("chapters");
    }

    public static Path getGlobalDirectory() {
        return FabricLoader.getInstance().getGameDir().resolve("questz").resolve("chapters");
    }

    private static Path getGlobalBackupDirectory() {
        return FabricLoader.getInstance().getGameDir().resolve("questz").resolve("backups").resolve(LocalDateTime.now().format(BACKUP_FORMAT));
    }

    private static RegistryOps<JsonElement> ops(MinecraftServer server) {
        return RegistryOps.of(JsonOps.INSTANCE, server.getRegistryManager());
    }

    private static List<Path> listChapterFiles(Path directory) {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".json")).sorted().toList();
        } catch (IOException exception) {
            QuestzMain.LOGGER.error("Failed to list quest chapters in {}", directory, exception);
            return List.of();
        }
    }

    @Nullable
    private static JsonObject readFile(Path file) {
        try (Reader reader = Files.newBufferedReader(file)) {
            JsonElement element = JsonParser.parseReader(reader);
            if (element.isJsonObject()) {
                return element.getAsJsonObject();
            }
            QuestzMain.LOGGER.error("Quest chapter {} is not a JSON object", file);
        } catch (Exception exception) {
            QuestzMain.LOGGER.error("Failed to read quest chapter {}", file, exception);
        }
        return null;
    }

    private static Map<String, List<Path>> filesById(Path directory) {
        Map<String, List<Path>> files = new LinkedHashMap<>();
        for (Path file : listChapterFiles(directory)) {
            JsonObject json = readFile(file);
            String id = json != null ? idOf(json) : null;
            if (id != null) {
                files.computeIfAbsent(id, key -> new ArrayList<>()).add(file);
            }
        }
        return files;
    }

    public static Set<String> getWorldChapterIds(MinecraftServer server) {
        return filesById(getChapterDirectory(server)).keySet();
    }

    @Nullable
    private static String idOf(JsonElement element) {
        if (element != null && element.isJsonObject()) {
            JsonElement id = element.getAsJsonObject().get("id");
            if (id != null && id.isJsonPrimitive()) {
                return id.getAsString();
            }
        }
        return null;
    }

    private static JsonArray arrayOf(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private static Set<String> stringsOf(JsonObject object, String key) {
        Set<String> values = new HashSet<>();
        JsonElement element = object.get(key);
        if (element != null && element.isJsonArray()) {
            element.getAsJsonArray().forEach(value -> {
                if (value.isJsonPrimitive()) {
                    values.add(value.getAsString());
                }
            });
        } else if (element != null && element.isJsonPrimitive()) {
            values.add(element.getAsString());
        }
        return values;
    }

    private static void collectQuestIds(JsonObject layer, Set<String> questIds) {
        for (JsonElement quest : arrayOf(layer, QUESTS_KEY)) {
            String questId = idOf(quest);
            if (questId != null) {
                questIds.add(questId);
            }
        }
        questIds.addAll(stringsOf(layer, REMOVED_QUESTS_KEY));
    }

    private static void mergeLayer(Map<String, JsonObject> merged, JsonObject layer, String source) {
        String id = idOf(layer);
        if (id == null) {
            QuestzMain.LOGGER.error("Quest chapter {} has no id", source);
            return;
        }
        JsonElement removed = layer.get(REMOVED_KEY);
        if (removed != null && removed.isJsonPrimitive() && removed.getAsBoolean()) {
            merged.remove(id);
            return;
        }
        JsonObject current = merged.get(id);
        if (current == null) {
            JsonObject copy = layer.deepCopy();
            copy.remove(REMOVED_QUESTS_KEY);
            HEADER_KEYS.stream().filter(key -> copy.has(key) && copy.get(key).isJsonNull()).forEach(copy::remove);
            merged.put(id, copy);
            return;
        }
        JsonObject result = current.deepCopy();
        for (String key : HEADER_KEYS) {
            if (layer.has(key)) {
                if (layer.get(key).isJsonNull()) {
                    result.remove(key);
                } else {
                    result.add(key, layer.get(key).deepCopy());
                }
            }
        }
        Set<String> removedQuests = stringsOf(layer, REMOVED_QUESTS_KEY);
        Map<String, JsonElement> overrides = new LinkedHashMap<>();
        for (JsonElement quest : arrayOf(layer, QUESTS_KEY)) {
            String questId = idOf(quest);
            if (questId != null) {
                overrides.put(questId, quest.deepCopy());
            }
        }
        JsonArray quests = new JsonArray();
        for (JsonElement quest : arrayOf(result, QUESTS_KEY)) {
            String questId = idOf(quest);
            if (questId != null && removedQuests.contains(questId)) {
                continue;
            }
            JsonElement override = questId != null ? overrides.remove(questId) : null;
            quests.add(override != null ? override : quest);
        }
        overrides.values().forEach(quests::add);
        result.add(QUESTS_KEY, quests);
        merged.put(id, result);
    }

    @Nullable
    private static Chapter decode(RegistryOps<JsonElement> ops, JsonObject json, String id) {
        return Chapter.CODEC.parse(ops, json).resultOrPartial(error -> QuestzMain.LOGGER.error("Failed to parse quest chapter {}: {}", id, error)).orElse(null);
    }

    private static Map<String, Chapter> decodeAll(RegistryOps<JsonElement> ops, Map<String, JsonObject> merged) {
        Map<String, Chapter> chapters = new LinkedHashMap<>();
        merged.forEach((id, json) -> {
            Chapter chapter = decode(ops, json, id);
            if (chapter != null) {
                chapters.put(chapter.id(), chapter);
            }
        });
        return chapters;
    }

    public static LoadResult load(MinecraftServer server) {
        RegistryOps<JsonElement> ops = ops(server);
        Map<String, JsonObject> merged = new LinkedHashMap<>();
        Set<String> packQuestIds = new HashSet<>();

        Map<Identifier, Resource> resources = new TreeMap<>(server.getResourceManager().findResources(PACK_FOLDER, id -> id.getPath().endsWith(".json")));
        for (Map.Entry<Identifier, Resource> entry : resources.entrySet()) {
            try (Reader reader = entry.getValue().getReader()) {
                JsonElement element = JsonParser.parseReader(reader);
                if (element.isJsonObject()) {
                    collectQuestIds(element.getAsJsonObject(), packQuestIds);
                    mergeLayer(merged, element.getAsJsonObject(), entry.getKey().toString());
                } else {
                    QuestzMain.LOGGER.error("Quest chapter {} is not a JSON object", entry.getKey());
                }
            } catch (Exception exception) {
                QuestzMain.LOGGER.error("Failed to read quest chapter {}", entry.getKey(), exception);
            }
        }
        Map<String, Chapter> datapackBase = decodeAll(ops, merged);

        for (Path file : listChapterFiles(getGlobalDirectory())) {
            JsonObject layer = readFile(file);
            if (layer != null) {
                collectQuestIds(layer, packQuestIds);
                mergeLayer(merged, layer, file.toString());
            }
        }
        Map<String, Chapter> base = decodeAll(ops, merged);

        Map<String, Chapter> chapters = new LinkedHashMap<>(base);
        for (Path file : listChapterFiles(getChapterDirectory(server))) {
            JsonObject layer = readFile(file);
            String id = layer != null ? idOf(layer) : null;
            if (layer == null || id == null) {
                backup(file);
                continue;
            }
            if (!file.getFileName().toString().equals(id + ".json")) {
                QuestzMain.LOGGER.warn("Quest chapter file {} contains chapter id {}", file.getFileName(), id);
            }
            Map<String, JsonObject> single = new LinkedHashMap<>();
            if (merged.containsKey(id)) {
                single.put(id, merged.get(id));
            }
            mergeLayer(single, layer, file.toString());
            JsonObject json = single.get(id);
            if (json == null) {
                chapters.remove(id);
                continue;
            }
            Chapter chapter = decode(ops, json, id);
            if (chapter == null) {
                backup(file);
                continue;
            }
            chapters.put(id, chapter);
        }

        QuestBook book = new QuestBook(new ArrayList<>(chapters.values()));
        List<String> problems = book.getProblems().stream().filter(problem -> {
            int index = problem.indexOf(MISSING_DEPENDENCY);
            return index < 0 || !packQuestIds.contains(problem.substring(index + MISSING_DEPENDENCY.length()));
        }).toList();
        problems.forEach(problem -> QuestzMain.LOGGER.warn("Quest book problem: {}", problem));
        return new LoadResult(book, Map.copyOf(base), Map.copyOf(datapackBase), problems);
    }

    private static void backup(Path file) {
        Path backup = file.resolveSibling(file.getFileName() + ".bak");
        try {
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            QuestzMain.LOGGER.warn("Saved a backup of {} to {}", file.getFileName(), backup.getFileName());
        } catch (IOException exception) {
            QuestzMain.LOGGER.error("Failed to back up quest chapter {}", file.getFileName(), exception);
        }
    }

    @Nullable
    private static JsonObject encode(RegistryOps<JsonElement> ops, Chapter chapter) {
        return Chapter.CODEC.encodeStart(ops, chapter)
                .resultOrPartial(error -> QuestzMain.LOGGER.error("Failed to encode quest chapter {}: {}", chapter.id(), error))
                .filter(JsonElement::isJsonObject)
                .map(JsonElement::getAsJsonObject)
                .orElse(null);
    }

    @Nullable
    private static JsonElement encode(RegistryOps<JsonElement> ops, Quest quest) {
        return Quest.CODEC.encodeStart(ops, quest).result().orElse(null);
    }

    @Nullable
    private static JsonObject difference(JsonObject json, JsonObject base) {
        JsonObject result = new JsonObject();
        result.add("id", json.get("id"));
        for (String key : HEADER_KEYS) {
            JsonElement value = json.get(key);
            if (!Objects.equals(value, base.get(key))) {
                result.add(key, value != null ? value : JsonNull.INSTANCE);
            }
        }
        Map<String, JsonElement> baseQuests = new LinkedHashMap<>();
        for (JsonElement quest : arrayOf(base, QUESTS_KEY)) {
            String questId = idOf(quest);
            if (questId != null) {
                baseQuests.put(questId, quest);
            }
        }
        JsonArray quests = new JsonArray();
        Set<String> present = new HashSet<>();
        for (JsonElement quest : arrayOf(json, QUESTS_KEY)) {
            String questId = idOf(quest);
            present.add(questId);
            if (!quest.equals(baseQuests.get(questId))) {
                quests.add(quest);
            }
        }
        if (!quests.isEmpty()) {
            result.add(QUESTS_KEY, quests);
        }
        JsonArray removed = new JsonArray();
        baseQuests.keySet().stream().filter(questId -> !present.contains(questId)).forEach(removed::add);
        if (!removed.isEmpty()) {
            result.add(REMOVED_QUESTS_KEY, removed);
        }
        return result.size() > 1 ? result : null;
    }

    @Nullable
    private static JsonObject layerFor(RegistryOps<JsonElement> ops, Chapter chapter, @Nullable Chapter base) {
        JsonObject json = encode(ops, chapter);
        if (json == null || base == null) {
            return json;
        }
        JsonObject baseJson = encode(ops, base);
        return baseJson == null ? json : difference(json, baseJson);
    }

    public static boolean saveChapter(MinecraftServer server, Chapter chapter, @Nullable Chapter base) {
        RegistryOps<JsonElement> ops = ops(server);
        if (encode(ops, chapter) == null) {
            return false;
        }
        JsonObject json = layerFor(ops, chapter, base);
        if (json == null) {
            return deleteFile(server, chapter.id());
        }
        return writeFile(getChapterDirectory(server), chapter.id(), json);
    }

    private static JsonObject removedMarker(String chapterId) {
        JsonObject marker = new JsonObject();
        marker.addProperty("id", chapterId);
        marker.addProperty(REMOVED_KEY, true);
        return marker;
    }

    public static boolean deleteChapter(MinecraftServer server, String chapterId, boolean inBase) {
        if (!inBase) {
            return deleteFile(server, chapterId);
        }
        return writeFile(getChapterDirectory(server), chapterId, removedMarker(chapterId));
    }

    public static boolean hasOverride(MinecraftServer server, String chapterId) {
        return Files.exists(getChapterDirectory(server).resolve(chapterId + ".json"));
    }

    public static boolean deleteFile(MinecraftServer server, String chapterId) {
        try {
            Files.deleteIfExists(getChapterDirectory(server).resolve(chapterId + ".json"));
            return true;
        } catch (IOException exception) {
            QuestzMain.LOGGER.error("Failed to delete quest chapter {}", chapterId, exception);
            return false;
        }
    }

    @Nullable
    public static ExportResult export(MinecraftServer server, QuestBook book, Map<String, Chapter> datapackBase, @Nullable String onlyChapter) {
        RegistryOps<JsonElement> ops = ops(server);
        Map<String, List<Path>> worldFiles = filesById(getChapterDirectory(server));
        if (onlyChapter != null) {
            worldFiles.keySet().retainAll(Set.of(onlyChapter));
        }
        if (worldFiles.isEmpty()) {
            return new ExportResult(0, null);
        }
        Path globalDirectory = getGlobalDirectory();
        Map<String, List<Path>> globalFiles = filesById(globalDirectory);
        Path backup = getGlobalBackupDirectory();
        boolean backedUp = false;
        try {
            for (String chapterId : worldFiles.keySet()) {
                for (Path file : globalFiles.getOrDefault(chapterId, List.of())) {
                    Files.createDirectories(backup);
                    Files.move(file, backup.resolve(file.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
                    backedUp = true;
                }
                Chapter chapter = book.getChapter(chapterId);
                if (chapter != null) {
                    chapter = withoutMissingDependencies(chapter, book);
                }
                Chapter datapackChapter = datapackBase.get(chapterId);
                JsonObject json = chapter == null ? datapackChapter != null ? removedMarker(chapterId) : null : layerFor(ops, chapter, datapackChapter);
                if (json != null && !writeFile(globalDirectory, chapterId, json)) {
                    return null;
                }
                for (Path file : worldFiles.get(chapterId)) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException exception) {
            QuestzMain.LOGGER.error("Failed to export the quest chapters", exception);
            return null;
        }
        QuestzMain.LOGGER.info("Exported {} quest chapters to {}", worldFiles.size(), globalDirectory);
        return new ExportResult(worldFiles.size(), backedUp ? backup : null);
    }

    private static Chapter withoutMissingDependencies(Chapter chapter, QuestBook book) {
        Chapter result = chapter;
        for (Quest quest : chapter.quests()) {
            List<String> existing = quest.dependencies().stream().filter(id -> book.getQuest(id) != null).toList();
            if (existing.size() != quest.dependencies().size()) {
                result = result.withQuest(quest.withDependencies(existing));
            }
        }
        return result;
    }

    public static Map<String, Boolean> computeWorldChanges(MinecraftServer server, QuestBook book, Map<String, Chapter> base) {
        Map<String, Boolean> changes = new HashMap<>();
        if (base.isEmpty()) {
            return changes;
        }
        RegistryOps<JsonElement> ops = ops(server);
        Map<String, Quest> baseQuests = new HashMap<>();
        Map<String, String> baseChapters = new HashMap<>();
        for (Chapter chapter : base.values()) {
            for (Quest quest : chapter.quests()) {
                baseQuests.put(quest.id(), quest);
                baseChapters.put(quest.id(), chapter.id());
            }
        }
        for (Chapter chapter : book.getChapters()) {
            for (Quest quest : chapter.quests()) {
                Quest baseQuest = baseQuests.get(quest.id());
                if (baseQuest == null) {
                    changes.put(quest.id(), true);
                } else if (!chapter.id().equals(baseChapters.get(quest.id())) || !Objects.equals(encode(ops, quest), encode(ops, baseQuest))) {
                    changes.put(quest.id(), false);
                }
            }
        }
        return changes;
    }

    private static boolean writeFile(Path directory, String chapterId, JsonObject json) {
        Path file = directory.resolve(chapterId + ".json");
        Path temporary = directory.resolve(chapterId + ".json.tmp");
        try {
            Files.createDirectories(directory);
            Files.writeString(temporary, GSON.toJson(json));
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException exception) {
            QuestzMain.LOGGER.error("Failed to save quest chapter {}", chapterId, exception);
            return false;
        }
    }

}
