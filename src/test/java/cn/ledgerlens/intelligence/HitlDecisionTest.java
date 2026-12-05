package cn.ledgerlens.intelligence;

import cn.ledgerlens.shared.Problem;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class HitlDecisionTest {
    @Test void reviewerMustBeUnambiguous(){
        assertThat(new HITLApi.Decision(null,"已查证","同意执行").resolve()).isTrue();
        assertThat(new HITLApi.Decision(null,"材料缺失","不同意").resolve()).isFalse();
        assertThatThrownBy(()->new HITLApi.Decision(true,"材料缺失","拒绝").resolve()).isInstanceOf(Problem.class);
        assertThatThrownBy(()->new HITLApi.Decision(null,"","先同意或拒绝？").resolve()).isInstanceOf(Problem.class);
    }
}
