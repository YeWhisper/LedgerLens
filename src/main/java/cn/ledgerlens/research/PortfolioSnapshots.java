package cn.ledgerlens.research;

import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;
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
    private final SnapshotMapper mapper;
    private final JsonCodec json;

    PortfolioSnapshots(SnapshotMapper mapper, JsonCodec json) {
        this.mapper = mapper;
        this.json = json;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean importSnapshot(Actor actor, UUID id, Snapshot snapshot) {
        snapshot.validateBusinessRules();
        String body = json.write(snapshot);
        int added = mapper.insertIfAbsent(actor.tenant(), id, body, actor.subject());
        if (added == 0 && !Boolean.TRUE.equals(
            mapper.matches(body, actor.tenant(), id))) {
            throw Problem.conflict("SNAPSHOT_IMMUTABLE");
        }
        return added == 1;
    }

    public Snapshot read(String tenant, UUID id) {
        String payload = mapper.payload(tenant, id).orElseThrow(Problem::missing);
        return json.read(payload, Snapshot.class);
    }
}
