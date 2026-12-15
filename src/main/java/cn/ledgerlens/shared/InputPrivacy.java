package cn.ledgerlens.shared;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * 组合查询无需个人联系方式。只处理能可靠识别的常见格式，原始问题不写入任务表。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class InputPrivacy {
    private static final Pattern EMAIL = Pattern.compile("(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}");
    private static final Pattern NUMBER =
        Pattern.compile("(?<![0-9])(?:[0-9]{17}[0-9Xx]|[0-9]{13,19}|1[3-9][0-9]{9})(?![0-9])");

    private InputPrivacy() {
    }

    /**
     * 从文本中删除所有个人联系方式。
     *
     * @param text      待处理的文本
     * @param maxLength 删除后的文本最大长度
     * @return 删除后的文本
     */
    public static String redact(String text, int maxLength) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        String result = NUMBER.matcher(EMAIL.matcher(normalized).replaceAll("[邮箱]")).replaceAll("[号码]");
        if (result.length() > maxLength) {
            throw Problem.bad("NORMALIZED_TEXT_TOO_LONG");
        }
        return result;
    }
}
