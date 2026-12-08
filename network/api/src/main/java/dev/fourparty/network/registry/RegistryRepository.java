package dev.fourparty.network.registry;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Members and BIN ranges (V1; ADR 0022). */
@Repository
public class RegistryRepository {

    private static final String MEMBER_COLUMNS = """
            m.id, m.code, m.name, m.role, m.status, m.endpoint, m.disputes_enabled, m.created_at,
            coalesce((SELECT array_agg(b.prefix ORDER BY b.prefix) FROM bin_ranges b WHERE b.issuer_id = m.id),
                     '{}') AS bins
            """;

    private final JdbcTemplate jdbc;

    public RegistryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Member> findAll() {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM members m ORDER BY m.code", RegistryRepository::member);
    }

    Optional<Member> find(String code) {
        return jdbc
                .query(
                        "SELECT " + MEMBER_COLUMNS + " FROM members m WHERE m.code = ?",
                        RegistryRepository::member,
                        code)
                .stream()
                .findFirst();
    }

    /** The member, locked until the transaction ends: PUTs of one member run one after the other. */
    Optional<Member> lock(String code) {
        return jdbc
                .query(
                        "SELECT " + MEMBER_COLUMNS + " FROM members m WHERE m.code = ? FOR UPDATE",
                        RegistryRepository::member,
                        code)
                .stream()
                .findFirst();
    }

    /** Returns false if the code is taken (a concurrent PUT created it first). */
    boolean insertIssuer(UUID id, String code, String name, String endpoint, byte[] outboundKey, Instant now) {
        return jdbc.update("""
                        INSERT INTO members (id, code, name, role, endpoint, outbound_key_ciphertext, created_at, updated_at)
                        VALUES (?, ?, ?, 'ISSUER', ?, ?, ?, ?) ON CONFLICT (code) DO NOTHING
                        """, id, code, name, endpoint, outboundKey, Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    boolean insertAcquirer(UUID id, String code, String name, String inboundKeySha256, Instant now) {
        return jdbc.update("""
                        INSERT INTO members (id, code, name, role, inbound_key_sha256, created_at, updated_at)
                        VALUES (?, ?, ?, 'ACQUIRER', ?, ?, ?) ON CONFLICT (code) DO NOTHING
                        """, id, code, name, inboundKeySha256, Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    void updateIssuer(UUID id, String name, String endpoint, byte[] outboundKey, Instant now) {
        jdbc.update("""
                UPDATE members SET name = ?, endpoint = ?, outbound_key_ciphertext = coalesce(?, outbound_key_ciphertext),
                    updated_at = ?
                WHERE id = ?
                """, name, endpoint, outboundKey, Timestamp.from(now), id);
    }

    void updateName(UUID id, String name, Instant now) {
        jdbc.update("UPDATE members SET name = ?, updated_at = ? WHERE id = ?", name, Timestamp.from(now), id);
    }

    void setStatus(UUID id, String status, Instant now) {
        jdbc.update("UPDATE members SET status = ?, updated_at = ? WHERE id = ?", status, Timestamp.from(now), id);
    }

    void setDisputesEnabled(UUID id, boolean enabled, Instant now) {
        jdbc.update(
                "UPDATE members SET disputes_enabled = ?, updated_at = ? WHERE id = ?",
                enabled,
                Timestamp.from(now),
                id);
    }

    void setInboundKey(UUID id, String sha256, Instant now) {
        jdbc.update(
                "UPDATE members SET inbound_key_sha256 = ?, updated_at = ? WHERE id = ?",
                sha256,
                Timestamp.from(now),
                id);
    }

    Optional<byte[]> outboundKeyCiphertext(UUID id) {
        return jdbc
                .query("SELECT outbound_key_ciphertext FROM members WHERE id = ?", (rs, rowNum) -> rs.getBytes(1), id)
                .stream()
                .findFirst();
    }

    /** An ACTIVE acquirer with this key's hash (C2: who is calling). */
    Optional<Member> findActiveAcquirerByKeyHash(String sha256) {
        return jdbc
                .query(
                        "SELECT " + MEMBER_COLUMNS
                                + " FROM members m WHERE m.inbound_key_sha256 = ? AND m.role = 'ACQUIRER' AND m.status = 'ACTIVE'",
                        RegistryRepository::member,
                        sha256)
                .stream()
                .findFirst();
    }

    /** An issuer calling the network's issuer API (disputes, ADR 0036) with the key the network gave it. */
    Optional<Member> findActiveIssuerByKeyHash(String sha256) {
        return jdbc
                .query(
                        "SELECT " + MEMBER_COLUMNS
                                + " FROM members m WHERE m.inbound_key_sha256 = ? AND m.role = 'ISSUER' AND m.status = 'ACTIVE'",
                        RegistryRepository::member,
                        sha256)
                .stream()
                .findFirst();
    }

    // --- BINs.

    Optional<BinRange> findBin(String prefix) {
        return jdbc.query("""
                        SELECT b.id, b.prefix, m.code, b.created_at FROM bin_ranges b JOIN members m ON m.id = b.issuer_id
                        WHERE b.prefix = ?
                        """, RegistryRepository::bin, prefix).stream().findFirst();
    }

    /**
     * Returns false if the prefix is taken or overlaps another: {@code ON CONFLICT DO NOTHING} with no
     * target covers both the unique prefix and the exclusion constraint, so a concurrent insert can't
     * slip past a check made before it.
     */
    boolean insertBin(UUID issuerId, String prefix, Instant now) {
        return jdbc.update(
                        "INSERT INTO bin_ranges (issuer_id, prefix, created_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                        issuerId,
                        prefix,
                        Timestamp.from(now))
                == 1;
    }

    void deleteBin(UUID issuerId, String prefix) {
        jdbc.update("DELETE FROM bin_ranges WHERE issuer_id = ? AND prefix = ?", issuerId, prefix);
    }

    /**
     * The BIN range that contains every card number starting with {@code digits} (6-11 of them). At most
     * one exists, since ranges never overlap; served by the exclusion constraint's GiST index.
     */
    Optional<BinRange> route(String digits) {
        long scale = (long) Math.pow(10, 11 - digits.length());
        long low = Long.parseLong(digits) * scale;
        return jdbc.query("""
                        SELECT b.id, b.prefix, m.code, b.created_at FROM bin_ranges b JOIN members m ON m.id = b.issuer_id
                        WHERE b.range @> int8range(?, ?)
                        """, RegistryRepository::bin, low, low + scale).stream()
                .findFirst();
    }

    private static Member member(ResultSet rs, int rowNum) throws SQLException {
        Array bins = rs.getArray("bins");
        return new Member(
                rs.getObject("id", UUID.class),
                rs.getString("code"),
                rs.getString("name"),
                rs.getString("role"),
                rs.getString("status"),
                rs.getString("endpoint"),
                Arrays.asList((String[]) bins.getArray()),
                rs.getBoolean("disputes_enabled"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static BinRange bin(ResultSet rs, int rowNum) throws SQLException {
        return new BinRange(
                rs.getObject("id", UUID.class),
                rs.getString("prefix"),
                rs.getString("code"),
                rs.getTimestamp("created_at").toInstant());
    }
}
