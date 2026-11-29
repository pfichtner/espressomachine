import com.github.pfichtner.espressomachine.api.Serial;

// Golden for boxed-null handling (collectVarargs / collectBoxedNulls / isBoxedNull):
//   - an ordinary null is emitted as a normal null pointer (inttoptr i32 0);
//   - a boxed primitive whose null does not escape is spliced and the null is
//     suppressed (no inttoptr line);
//   - a boxed primitive whose null also escapes as a real object is given its own
//     %bn name, and that reference is what the escape resolves to.
// use() is side-effectful so TeaVM keeps the escaping call instead of DCE-ing it.
public class BoxingNull {
    static void use(Object o) {
        Serial.printf("x");
    }

    public static void main(String[] args) {
         // ordinary null -> %vN = inttoptr i32 0 to ptr
        Object a = null;
        use(a);

         // dead boxed primitive: spliced into printf, never escapes -> null suppressed
        Integer dead = Integer.valueOf(7);
        Serial.printf("a=%d\r\n", dead);

         // escaping boxed primitive: spliced and escapes as an object -> %bn
        Integer esc = Integer.valueOf(9);
        Serial.printf("b=%d\r\n", esc);
        use(esc);
    }
}
