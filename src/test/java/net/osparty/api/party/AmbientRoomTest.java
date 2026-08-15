package net.osparty.api.party;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import net.osparty.api.transport.SocketSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The ambient room: a live party for a group that formed in the game rather than on the board, opened with
 * {@code attend} instead of {@code host}.
 *
 * <p>What these cover is the one rule that makes such a room safe to key on something derivable. Its key is
 * computed from a friends chat and an activity, so anyone who can join that channel can compute it — and so
 * knowing it has to be worth nothing. Nobody is admitted by arriving; an attendee is seated only once
 * another attendee reports standing next to it and it reports the same back, and until then it is sent no
 * live state at all.
 */
class AmbientRoomTest {
	private static final long MEMBER_TIMEOUT_MS = 90_000L;
	private static final String ROOM = "ambient-room-key";

	private static final net.osparty.api.service.PlayerIdService PLAYER_IDS =
		new net.osparty.api.service.PlayerIdService("test-salt");

	private final ObjectMapper mapper = new ObjectMapper();
	private PartyFrameHandler handler;
	private PartyManager manager;

	private FakeSession alice;
	private FakeSession bob;
	private FakeSession lurker;
	private List<String> aliceOut;
	private List<String> bobOut;
	private List<String> lurkerOut;

	@BeforeEach
	void setUp() {
		NodeIdentity node = new NodeIdentity("node-a", true);
		manager = new PartyManager(mapper, new LocalPartyOwnershipService(node), node, new LocalPartyBus(),
			new LocalNodeLoadRegistry(), id -> { }, MEMBER_TIMEOUT_MS, PLAYER_IDS);
		handler = new PartyFrameHandler(manager, mapper, new LocalPartyAdmissionService());
		aliceOut = new ArrayList<>();
		bobOut = new ArrayList<>();
		lurkerOut = new ArrayList<>();
		alice = session("alice", aliceOut);
		bob = session("bob", bobOut);
		lurker = session("lurker", lurkerOut);
		handler.onOpen(alice);
		handler.onOpen(bob);
		handler.onOpen(lurker);
	}

	/** The whole admission rule, in one pass: nobody is seated by arriving, and a mutual pair is seated together. */
	@Test
	void attendeesAreSeatedOnlyWhenTheyNameEachOther() throws Exception {
		attend(alice, "Alice", 111, "\"Bob\"");
		assertThat(last(aliceOut, "welcome").get("status").asText()).isEqualTo("PENDING");
		// Alone, and told about nobody: an unseated attendee's roster is itself.
		assertThat(last(aliceOut, "roster").get("members")).hasSize(1);

		attend(bob, "Bob", 222, "\"Alice\"");

		assertThat(statusOf(last(aliceOut, "roster"), memberId(aliceOut))).isEqualTo("MEMBER");
		assertThat(statusOf(last(bobOut, "roster"), memberId(bobOut))).isEqualTo("MEMBER");
		assertThat(last(aliceOut, "roster").get("members")).hasSize(2);
	}

	/**
	 * The attack this exists to stop: someone who derived the room key and is nowhere near the group. They may
	 * name the whole party — the friends chat's member list is not a secret to anyone in it — and it buys
	 * nothing, because no client that is actually there names them back.
	 */
	@Test
	void anAttendeeNobodyNamesIsNeverSeatedAndIsRelayedNothing() throws Exception {
		attend(alice, "Alice", 111, "\"Bob\"");
		attend(bob, "Bob", 222, "\"Alice\"");
		attend(lurker, "Lurker", 333, "\"Alice\",\"Bob\"");

		assertThat(statusOf(last(lurkerOut, "roster"), memberId(lurkerOut))).isEqualTo("PENDING");
		assertThat(last(lurkerOut, "roster").get("members")).hasSize(1);

		send(alice, "{\"t\":\"update\",\"s\":{\"currentHp\":50,\"inventory\":[995]}}");
		manager.flushRooms();

		// The seated peer is caught up; the one nobody can see is not.
		assertThat(countOf(bobOut, "mu")).isEqualTo(1);
		assertThat(countOf(lurkerOut, "mu")).isZero();
	}

	/** One-way is not enough: being named by the group does not seat someone who names nobody. */
	@Test
	void beingNamedWithoutNamingBackIsNotEnough() throws Exception {
		attend(alice, "Alice", 111, "\"Bob\"");
		attend(bob, "Bob", 222, "");

		assertThat(statusOf(last(aliceOut, "roster"), memberId(aliceOut))).isEqualTo("PENDING");
		assertThat(statusOf(last(bobOut, "roster"), memberId(bobOut))).isEqualTo("PENDING");
	}

	/**
	 * The ordinary case of someone walking up: the group is already in the room and has not named the
	 * newcomer yet, so it says so again and both are seated. Re-attending is a report, not a second arrival —
	 * the room must not grow a duplicate row for a client it already holds.
	 */
	@Test
	void aLaterSightingSeatsTheNewcomerWithoutReseatingTheReporter() throws Exception {
		attend(alice, "Alice", 111, "");
		attend(bob, "Bob", 222, "\"Alice\"");
		assertThat(statusOf(last(bobOut, "roster"), memberId(bobOut))).isEqualTo("PENDING");

		int welcomes = countOf(aliceOut, "welcome");
		// Alice's scene catches up with Bob standing there.
		attend(alice, "Alice", 111, "\"Bob\"");

		assertThat(countOf(aliceOut, "welcome")).isEqualTo(welcomes);
		assertThat(last(aliceOut, "roster").get("members")).hasSize(2);
		assertThat(statusOf(last(aliceOut, "roster"), memberId(bobOut))).isEqualTo("MEMBER");
		assertThat(statusOf(last(bobOut, "roster"), memberId(aliceOut))).isEqualTo("MEMBER");
	}

	/** Names cross clients as the game renders them: non-breaking spaces and whatever case they were typed in. */
	@Test
	void namesAreMatchedTheWayTheGameWritesThem() throws Exception {
		attend(alice, "A Player", 111, "\"other\\u00a0guy\"");
		attend(bob, "Other Guy", 222, "\"a player\"");

		assertThat(statusOf(last(aliceOut, "roster"), memberId(aliceOut))).isEqualTo("MEMBER");
		assertThat(statusOf(last(bobOut, "roster"), memberId(bobOut))).isEqualTo("MEMBER");
	}

	/**
	 * There is no host here, and nothing an attendee can send makes it one. Every host-only frame is refused
	 * by the guard the room already had, because no member id is ever 0.
	 */
	@Test
	void nobodyCanAdministerAnAmbientRoom() throws Exception {
		attend(alice, "Alice", 111, "\"Bob\"");
		attend(bob, "Bob", 222, "\"Alice\"");
		long bobId = memberId(bobOut);

		send(alice, "{\"t\":\"command\",\"action\":\"ADMIT\",\"target\":" + bobId + "}");
		send(alice, "{\"t\":\"command\",\"action\":\"KICK\",\"target\":" + bobId + "}");
		send(alice, "{\"t\":\"setCapacity\",\"capacity\":99}");
		send(alice, "{\"t\":\"setLocked\",\"locked\":true}");
		send(alice, "{\"t\":\"transferHost\",\"kind\":\"OFFER\",\"target\":" + bobId + "}");

		assertThat(last(bobOut, "kicked")).isNull();
		JsonNode roster = last(aliceOut, "roster");
		assertThat(roster.get("members")).hasSize(2);
		assertThat(roster.hasNonNull("host")).isFalse();
		assertThat(roster.get("capacity").asInt()).isEqualTo(5);
		assertThat(roster.get("locked").asBoolean()).isFalse();
	}

	/**
	 * A hosted party ends with its host; an ambient one has none to end with. Whoever opened it leaving is
	 * just an attendee leaving, and the rest of the group keeps the room.
	 */
	@Test
	void theRoomOutlivesTheAttendeeThatOpenedIt() throws Exception {
		attend(alice, "Alice", 111, "\"Bob\"");
		attend(bob, "Bob", 222, "\"Alice\"");

		send(alice, "{\"t\":\"leave\"}");

		assertThat(last(bobOut, "roster").get("closed").asBoolean()).isFalse();
		assertThat(last(bobOut, "roster").get("members")).hasSize(1);
		assertThat(manager.room(ROOM)).isNotNull();
	}

	/** An advertised party's passphrase is not a room anyone attends, however the key was arrived at. */
	@Test
	void attendingAHostedRoomIsRefused() throws Exception {
		send(alice, "{\"t\":\"host\",\"room\":\"" + ROOM + "\",\"hostName\":\"Alice\",\"capacity\":3}");

		attend(bob, "Bob", 222, "\"Alice\"");

		assertThat(last(bobOut, "error").get("detail").asText()).isEqualTo("not ambient");
		assertThat(last(bobOut, "welcome")).isNull();
	}

	/** The room is as big as the activity is, so a crowded lobby cannot pour a whole friends chat into one. */
	@Test
	void theRoomIsCappedAtTheActivitysPartySize() throws Exception {
		FakeSession fourth = session("fourth", new ArrayList<>());
		handler.onOpen(fourth);
		// Capacity 2: Alice and Bob fill it between them.
		send(alice, attendFrame("Alice", 111, "\"Bob\"", 2));
		send(bob, attendFrame("Bob", 222, "\"Alice\"", 2));

		send(lurker, attendFrame("Lurker", 333, "\"Alice\"", 2));

		assertThat(last(lurkerOut, "error").get("detail").asText()).isEqualTo("room full");
		assertThat(last(lurkerOut, "welcome")).isNull();
	}

	// ---- helpers ------------------------------------------------------------

	/** Attend {@link #ROOM} as a five-person activity, naming {@code seen} (raw JSON array contents). */
	private void attend(FakeSession session, String name, long accountHash, String seen) {
		send(session, attendFrame(name, accountHash, seen, 5));
	}

	private static String attendFrame(String name, long accountHash, String seen, int capacity) {
		return "{\"t\":\"attend\",\"room\":\"" + ROOM + "\",\"activityId\":\"tob\",\"capacity\":" + capacity
			+ ",\"name\":\"" + name + "\",\"accountHash\":" + accountHash
			+ ",\"seen\":[" + seen + "]}";
	}

	private void send(FakeSession session, String json) {
		handler.onMessage(session.id(), json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/** The member id this connection was seated under, from its welcome. */
	private long memberId(List<String> out) throws Exception {
		return last(out, "welcome").get("m").asLong();
	}

	private JsonNode last(List<String> out, String type) throws Exception {
		JsonNode found = null;
		for (String json : out) {
			JsonNode node = mapper.readTree(json);
			if (type.equals(node.path("t").asText())) {
				found = node;
			}
		}
		return found;
	}

	private int countOf(List<String> out, String type) throws Exception {
		int n = 0;
		for (String json : out) {
			if (type.equals(mapper.readTree(json).path("t").asText())) {
				n++;
			}
		}
		return n;
	}

	private static String statusOf(JsonNode roster, long memberId) {
		for (JsonNode member : roster.get("members")) {
			if (member.get("m").asLong() == memberId) {
				return member.get("status").asText();
			}
		}
		return null;
	}

	private static FakeSession session(String id, List<String> out) {
		return new FakeSession(id, out);
	}

	/** As {@code PartyProtocolTest}'s, minus the fault injection none of these need. */
	private static final class FakeSession implements SocketSession {
		private final String id;
		private final List<String> out;
		private volatile boolean open = true;

		FakeSession(String id, List<String> out) {
			this.id = id;
			this.out = out;
		}

		@Override
		public String id() {
			return id;
		}

		@Override
		public boolean isOpen() {
			return open;
		}

		@Override
		public void send(byte[] frame) {
			out.add(new String(frame, java.nio.charset.StandardCharsets.UTF_8));
		}

		@Override
		public void sendText(String json) {
			out.add(json);
		}

		@Override
		public void close() {
			open = false;
		}

		@Override
		public boolean nodeHinted() {
			return false;
		}
	}
}
