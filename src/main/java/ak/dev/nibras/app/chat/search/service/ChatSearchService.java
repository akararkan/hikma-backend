package ak.dev.nibras.app.chat.search.service;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.search.document.ChatMessageDocument;
import ak.dev.nibras.app.chat.search.repository.ChatMessageSearchRepository;
import ak.dev.nibras.app.common.search.EsRetry;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.FetchSourceFilter;
import org.springframework.data.elasticsearch.core.query.SourceFilter;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Elasticsearch indexer + query service for chat messages. Indexing is async and
 * best-effort (never blocks the send path); the canonical store is Cassandra, so
 * a lost index write only means a message is temporarily unsearchable. Search is
 * always scoped to conversation ids the caller belongs to — the membership filter
 * is applied inside the ES query, so a user can never search a conversation they
 * are not in.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatSearchService {

    private static final String INDEX = "irc-chat-messages";

    /** Both query paths only read {@code messageId} — leave the bodies on the ES node. */
    private static final SourceFilter ID_ONLY_SOURCE =
            FetchSourceFilter.of(null, new String[]{"messageId"}, null);

    private final ChatMessageSearchRepository searchRepo;
    private final ElasticsearchOperations esOps;

    // ── Indexing ────────────────────────────────────────────────────────────────

    /** Index a freshly sent/edited text message. SYSTEM + empty-body messages are skipped. */
    @Async
    public void indexAsync(MessageByIdEntity m) {
        if (m == null || MessageType.SYSTEM.name().equals(m.getType()) || !StringUtils.hasText(m.getBody())) {
            return;
        }
        if (Boolean.TRUE.equals(m.getLimited())) return;   // text moderation v2: a limited text is never searchable
        ChatMessageDocument doc = ChatMessageDocument.builder()
                .id(ChatMessageDocument.idOf(m.getMessageId()))
                .messageId(m.getMessageId())
                .conversationId(m.getConversationId() == null ? null : m.getConversationId().toString())
                .senderId(m.getSenderId() == null ? null : m.getSenderId().toString())
                .body(m.getBody())
                .bodyLoose(ak.dev.nibras.app.search.text.TextNormalizer.loose(m.getBody()))
                .type(m.getType())
                .createdAt(m.getCreatedAt())
                .build();
        try {
            EsRetry.run(() -> searchRepo.save(doc), "[CHAT-SEARCH] index " + m.getMessageId());
        } catch (Exception e) {
            log.warn("[CHAT-SEARCH] index {} failed: {}", m.getMessageId(), e.getMessage());
        }
    }

    /** Remove a message from the index (soft-delete or hard purge). */
    @Async
    public void deleteAsync(long messageId) {
        try {
            EsRetry.run(() -> searchRepo.deleteById(ChatMessageDocument.idOf(messageId)),
                    "[CHAT-SEARCH] delete " + messageId);
        } catch (Exception e) {
            log.warn("[CHAT-SEARCH] delete {} failed: {}", messageId, e.getMessage());
        }
    }

    /** Remove a whole page of messages from the index in one round trip — the
     *  whole-conversation purge sweeps thousands of ids, and one {@link #deleteAsync}
     *  per message would flood the async pool for no reason. Deliberately
     *  SYNCHRONOUS and deliberately throwing: the purge destroys the Cassandra
     *  rows that are the only record of these ids right after this call, so a
     *  failure must reach the caller and defer the bucket to the next night —
     *  an async fire-and-forget here would strand message bodies in the index
     *  forever. Ids that were never indexed (SYSTEM, media-only) are silently
     *  absent, which is fine. */
    public void deleteBatch(java.util.Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        List<String> docIds = messageIds.stream().map(ChatMessageDocument::idOf).toList();
        EsRetry.run(() -> searchRepo.deleteAllById(docIds),
                "[CHAT-SEARCH] purge batch of " + docIds.size());
    }

    /**
     * BF1 (re-index job): index a page of messages in ONE round trip, synchronously and throwing, so the job can record
     * the page as done only when it really is. Returns how many documents were written. The caller decides what is
     * indexable (it skips SYSTEM, empty, deleted and held messages, and removes them from the index instead).
     */
    public int indexBatch(java.util.Collection<MessageByIdEntity> messages) {
        if (messages == null || messages.isEmpty()) return 0;
        List<ChatMessageDocument> docs = new java.util.ArrayList<>(messages.size());
        for (MessageByIdEntity m : messages) {
            docs.add(ChatMessageDocument.builder()
                    .id(ChatMessageDocument.idOf(m.getMessageId()))
                    .messageId(m.getMessageId())
                    .conversationId(m.getConversationId() == null ? null : m.getConversationId().toString())
                    .senderId(m.getSenderId() == null ? null : m.getSenderId().toString())
                    .body(m.getBody())
                    .bodyLoose(ak.dev.nibras.app.search.text.TextNormalizer.loose(m.getBody()))
                    .type(m.getType())
                    .createdAt(m.getCreatedAt())
                    .build());
        }
        EsRetry.run(() -> searchRepo.saveAll(docs), "[CHAT-SEARCH] reindex batch of " + docs.size());
        return docs.size();
    }

    // ── Query ─────────────────────────────────────────────────────────────────────

    /**
     * Ranked message ids matching {@code query}, restricted to {@code conversationIds}
     * (the caller's memberships). Returns an empty list when the index is missing
     * or the scope is empty; throws on a hard ES failure so the caller can fall
     * back to a bounded Cassandra scan.
     */
    public List<Long> searchMessageIds(Collection<UUID> conversationIds, String query, int size) {
        if (!StringUtils.hasText(query) || conversationIds == null || conversationIds.isEmpty()) {
            return List.of();
        }
        List<FieldValue> scope = conversationIds.stream()
                .map(id -> FieldValue.of(id.toString())).toList();

        Query esQuery = Query.of(q -> q.bool(b -> {
            // Relevance: fuzzy best-fields on the body, plus a phrase-prefix for typeahead.
            // Strict text OR the folded form — so "ڕێبوار", "رێبوار" and "ريبوار" find each other (same normalizer as tags/search).
            String loose = ak.dev.nibras.app.search.text.TextNormalizer.loose(query);
            b.must(m -> m.bool(bb -> {
                bb.should(s1 -> s1.match(mt -> mt.field("body").query(query).fuzziness("AUTO")));
                if (!loose.isBlank()) bb.should(s2 -> s2.match(mt -> mt.field("bodyLoose").query(loose).fuzziness("AUTO")));
                return bb.minimumShouldMatch("1");
            }));
            b.should(m -> m.matchPhrasePrefix(mp -> mp.field("body").query(query).boost(1.5f)));
            // Membership scope — the caller can only ever hit their own conversations.
            b.filter(f -> f.terms(t -> t.field("conversationId").terms(tt -> tt.value(scope))));
            // Never surface system messages.
            b.mustNot(mn -> mn.term(t -> t.field("type").value(MessageType.SYSTEM.name())));
            return b;
        }));

        NativeQuery nq = NativeQuery.builder()
                .withQuery(esQuery)
                .withPageable(PageRequest.of(0, size))
                .withTrackTotalHits(false)
                .withSourceFilter(ID_ONLY_SOURCE)
                .build();

        try {
            SearchHits<ChatMessageDocument> hits = EsRetry.call(
                    () -> esOps.search(nq, ChatMessageDocument.class, IndexCoordinates.of(INDEX)),
                    "[CHAT-SEARCH] query");
            return hits.stream().map(h -> h.getContent().getMessageId()).filter(java.util.Objects::nonNull).toList();
        } catch (Exception e) {
            if (EsRetry.isIndexNotFound(e)) {
                log.debug("[CHAT-SEARCH] empty (index not created yet)");
                return List.of();
            }
            throw e; // hard failure → caller falls back to a bounded Cassandra scan
        }
    }
}
