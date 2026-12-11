package cn.ledgerlens.intelligence.approval;

import cn.ledgerlens.shared.Problem;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
/**
 * 核对审批表单的输入能否解析为唯一的通过或拒绝决定。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class HitlDecisionTest {
    @Test void reviewerMustBeUnambiguous(){
        assertThat(new HitlController.Decision(null,"已查证","同意执行").resolve()).isTrue();
        assertThat(new HitlController.Decision(null,"材料缺失","不同意").resolve()).isFalse();
        assertThatThrownBy(()->new HitlController.Decision(true,"材料缺失","拒绝").resolve()).isInstanceOf(Problem.class);
        assertThatThrownBy(()->new HitlController.Decision(null,"","先同意或拒绝？").resolve()).isInstanceOf(Problem.class);
    }
}
