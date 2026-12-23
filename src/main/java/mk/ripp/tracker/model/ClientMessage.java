package mk.ripp.tracker.model;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = Swarm.class, name = "swarm"),
        @JsonSubTypes.Type(value = Announce.class, name = "announce"),
        @JsonSubTypes.Type(value = OutgoingOffer.class, name = "offer"),
        @JsonSubTypes.Type(value = OutgoingAnswer.class, name = "answer")
})
public sealed interface ClientMessage permits Swarm, Announce, OutgoingOffer, OutgoingAnswer {}