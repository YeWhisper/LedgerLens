package cn.ledgerlens.research;

import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static cn.ledgerlens.research.Domain.Actor;
import static cn.ledgerlens.research.Domain.Snapshot;

/**
 * 投研模块负责快照写入和按租户读取。工作台沿用同一份不可变估值。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class PortfolioSnapshots {
    private final JdbcTemplate db;
    private final JsonCodec json;

    PortfolioSnapshots(JdbcTemplate db, JsonCodec json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean importSnapshot(Actor actor, UUID id, Snapshot snapshot) {
        snapshot.validateBusinessRules();
        String body = json.write(snapshot);
        int added = db.update("""
            INSERT INTO snapshot(tenant,id,payload,imported_by) VALUES(?,?,?::jsonb,?)
            ON CONFLICT (tenant,id) DO NOTHING
            """, actor.tenant(), id, body, actor.subject());
        if (added == 0 && !Boolean.TRUE.equals(
            db.queryForObject("SELECT payload = ?::jsonb FROM snapshot WHERE tenant=? AND id=?", Boolean.class, body,
                actor.tenant(), id))) {
            throw Problem.conflict("SNAPSHOT_IMMUTABLE");
        }
        return added == 1;
    }

    public Snapshot read(String tenant, UUID id) {
        return db.query("SELECT payload FROM snapshot WHERE tenant=? AND id=?",
                (rs, n) -> json.read(rs.getString(1), Snapshot.class), tenant, id).stream().findFirst()
            .orElseThrow(Problem::missing);
    }
}
