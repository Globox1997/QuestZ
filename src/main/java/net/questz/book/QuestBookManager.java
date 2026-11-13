package net.questz.book;

import net.minecraft.server.MinecraftServer;
import net.questz.QuestzMain;
import net.questz.api.QuestzEvents;
import net.questz.storage.QuestStorage;
import net.questz.tracking.ActiveTasks;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

public class QuestBookManager {

    private static QuestBook book = QuestBook.EMPTY;
    private static Map<String, Chapter> base = Map.of();
    private static Map<String, Chapter> datapackBase = Map.of();
    private static List<String> problems = List.of();
    private static Map<String, Boolean> worldChanges = Map.of();

    public static QuestBook getBook() {
        return book;
    }

    public static Map<String, Chapter> getBase() {
        return base;
    }

    public static List<String> getProblems() {
        return problems;
    }

    public static Map<String, Boolean> getWorldChanges() {
        return worldChanges;
    }

    public static void load(MinecraftServer server) {
        QuestStorage.LoadResult result = QuestStorage.load(server);
        book = result.book();
        base = result.base();
        datapackBase = result.datapackBase();
        problems = result.problems();
        worldChanges = QuestStorage.computeWorldChanges(server, book, base);
        ActiveTasks.invalidateAll();
        QuestzEvents.BOOK_CHANGED.invoker().onBookChanged(server, book);
        QuestzMain.LOGGER.info("Loaded {} quest chapters with {} quests, {} chapters come from packs", book.getChapters().size(), book.getQuests().size(), base.size());
    }

    public static void unload() {
        book = QuestBook.EMPTY;
        base = Map.of();
        datapackBase = Map.of();
        problems = List.of();
        worldChanges = Map.of();
        ActiveTasks.invalidateAll();
    }

    public static boolean putChapter(MinecraftServer server, Chapter chapter) {
        if (!QuestStorage.saveChapter(server, chapter, base.get(chapter.id()))) {
            return false;
        }
        book = book.withChapter(chapter);
        worldChanges = QuestStorage.computeWorldChanges(server, book, base);
        ActiveTasks.invalidateAll();
        QuestzEvents.CHAPTER_CHANGED.invoker().onChapterChanged(server, chapter.id(), book.getChapter(chapter.id()));
        return true;
    }

    public static boolean removeChapter(MinecraftServer server, String chapterId) {
        if (!QuestStorage.deleteChapter(server, chapterId, base.containsKey(chapterId))) {
            return false;
        }
        book = book.withoutChapter(chapterId);
        worldChanges = QuestStorage.computeWorldChanges(server, book, base);
        ActiveTasks.invalidateAll();
        QuestzEvents.CHAPTER_CHANGED.invoker().onChapterChanged(server, chapterId, null);
        return true;
    }

    @Nullable
    public static Chapter getBaseChapterOf(String questId) {
        for (Chapter chapter : base.values()) {
            if (chapter.quests().stream().anyMatch(quest -> quest.id().equals(questId))) {
                return chapter;
            }
        }
        return null;
    }

    public static int revertAll(MinecraftServer server) {
        int reverted = 0;
        for (String chapterId : base.keySet()) {
            if (QuestStorage.hasOverride(server, chapterId) && QuestStorage.deleteFile(server, chapterId)) {
                reverted++;
            }
        }
        load(server);
        return reverted;
    }

    public static boolean revertChapter(MinecraftServer server, String chapterId) {
        if (!base.containsKey(chapterId) || !QuestStorage.deleteFile(server, chapterId)) {
            return false;
        }
        load(server);
        return true;
    }

    public static boolean revertQuest(MinecraftServer server, String questId) {
        Chapter baseChapter = getBaseChapterOf(questId);
        if (baseChapter == null) {
            return false;
        }
        Quest baseQuest = baseChapter.quests().stream().filter(quest -> quest.id().equals(questId)).findFirst().orElseThrow();
        Chapter current = book.getChapterOf(questId);
        if (current != null && !current.id().equals(baseChapter.id()) && !putChapter(server, current.withoutQuest(questId))) {
            return false;
        }
        Chapter target = book.getChapter(baseChapter.id());
        if (target == null) {
            target = baseChapter.withQuests(List.of());
        }
        return putChapter(server, target.withQuest(baseQuest));
    }

    @Nullable
    public static QuestStorage.ExportResult export(MinecraftServer server, @Nullable String chapterId) {
        QuestStorage.ExportResult result = QuestStorage.export(server, book, datapackBase, chapterId);
        if (result != null && result.chapters() > 0) {
            load(server);
        }
        return result;
    }

}
