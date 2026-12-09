package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory session registry. Sessions are never expired — the server is short-lived by design. */
final class SessionStore
{
  private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

  Session create(Session.Mode mode, ObjectNode templateJson, @Nullable ObjectNode instanceJson)
  {
    return create(mode, templateJson, instanceJson, "en");
  }

  Session create(Session.Mode mode, ObjectNode templateJson, @Nullable ObjectNode instanceJson,
      String language)
  {
    Session session = new Session(UUID.randomUUID().toString(), mode, templateJson, instanceJson,
        language);
    sessions.put(session.id, session);
    return session;
  }

  Optional<Session> get(String id)
  {
    return Optional.ofNullable(sessions.get(id));
  }

  List<Session> all()
  {
    return sessions.values().stream().sorted(Comparator.comparing(s -> s.createdAt)).toList();
  }
}
