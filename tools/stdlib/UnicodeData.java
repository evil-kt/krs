import java.util.function.IntUnaryOperator;

/** Extract Unicode properties from the pinned JDK, independently of the
 * Kotlin callers. Consecutive equal ranges are packed into (start,end,value).
 * For case conversions value is a signed offset from the original code unit. */
class UnicodeData {
    private static void emit(String name, IntUnaryOperator property) {
        int end = 0;
        int max = name.startsWith("cp_") ? Character.MAX_CODE_POINT : 0xffff;
        for (int first = 0; first <= max; first = end) {
            int value = property.applyAsInt(first);
            end = first + 1;
            while (end <= max && property.applyAsInt(end) == value) end++;
            if (value != 0) System.out.printf("%s\t%d\t%d\t%d%n", name, first, end - 1, value);
        }
    }
    public static void main(String[] args) {
        if (Runtime.version().feature() != 21) throw new IllegalStateException("Expected JDK 21");
        emit("isDefined", x -> Character.isDefined(x) ? 1 : 0);
        emit("isLetter", x -> Character.isLetter(x) ? 1 : 0);
        emit("isLetterOrDigit", x -> Character.isLetterOrDigit(x) ? 1 : 0);
        emit("isDigit", x -> Character.isDigit(x) ? 1 : 0);
        emit("isLowerCase", x -> Character.isLowerCase(x) ? 1 : 0);
        emit("isUpperCase", x -> Character.isUpperCase(x) ? 1 : 0);
        emit("isTitleCase", x -> Character.isTitleCase(x) ? 1 : 0);
        emit("isWhitespace", x -> Character.isWhitespace(x) || Character.isSpaceChar(x) ? 1 : 0);
        emit("upper", x -> Character.toUpperCase(x) - x);
        emit("lower", x -> Character.toLowerCase(x) - x);
        emit("title", x -> Character.toTitleCase(x) - x);
        emit("digit", x -> Character.digit(x, 36) + 1);
        emit("cp_category", Character::getType);
        emit("cp_upper", x -> Character.toUpperCase(x)-x);
        emit("cp_lower", x -> Character.toLowerCase(x)-x);
        emit("cp_title", x -> Character.toTitleCase(x)-x);
        emit("cp_isLowerCase", x -> Character.isLowerCase(x) ? 1 : 0);
        emit("cp_isUpperCase", x -> Character.isUpperCase(x) ? 1 : 0);
    }
}
