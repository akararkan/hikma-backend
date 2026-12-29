package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Own tests next to the golden ones: what prepareUpload may and may not send, and the HMAC edge cases. */
class ContactRulesTest {

    private static DeviceContact c(String... numbers) {
        return new DeviceContact(List.of(numbers));
    }

    @Test
    void contactTypeHasNoNameField() {
        List<String> fields = Arrays.stream(DeviceContact.class.getRecordComponents()).map(RecordComponent::getName).toList();
        assertThat(fields).containsExactly("numbers");
        for (Class<?> t : new Class<?>[]{UploadEntry.class, Prepared.class, PrepareStats.class}) {
            for (RecordComponent rc : t.getRecordComponents()) assertThat(rc.getName()).as(t.getSimpleName()).doesNotContainIgnoringCase("name");
        }
    }

    @Test
    void prepareUploadDropsLandlineOwnJunkAndDuplicates() {
        List<DeviceContact> book = List.of(
                c("0750 123 4567", "01 234 5678"),         // mobile + landline
                c("+964 750 123 4567"),                    // duplicate of #0 in another format
                c("0751 111 2222"),                        // the person's own number
                c("abc", ""),                              // junk
                c("0770 111 2222", "0770 111 2222"),       // duplicate inside one contact
                c("0750 123 4567", "0771 000 0000", "0772 000 0000", "0773 000 0000"));   // fourth number is over the limit
        Prepared p = ContactRules.prepareUpload(book, PrepareOptions.of("IQ", PhoneParser.INSTANCE).withOwn("+9647511112222"));
        assertThat(p.numbers()).containsExactly("+9647501234567", "+9647701112222", "+9647710000000", "+9647720000000");
        assertThat(p.entries().get(0).contactIndexes()).containsExactly(0, 1, 5);
        assertThat(p.stats().landline()).isEqualTo(1);
        assertThat(p.stats().own()).isEqualTo(1);
        assertThat(p.stats().invalid()).isEqualTo(2);
        assertThat(p.stats().duplicate()).isEqualTo(3);
        assertThat(p.stats().numbersOverLimit()).isEqualTo(1);
        assertThat(p.stats().unique()).isEqualTo(4);
        assertThat(p.batches()).hasSize(1);
    }

    @Test
    void prepareUploadPropertiesOnRandomBooks() {
        Random rnd = new Random(7);
        String own = "+9647509999999";
        for (int round = 0; round < 50; round++) {
            List<DeviceContact> book = new ArrayList<>();
            int n = rnd.nextInt(80);
            for (int i = 0; i < n; i++) {
                List<String> nums = new ArrayList<>();
                for (int k = rnd.nextInt(5); k > 0; k--) {
                    switch (rnd.nextInt(5)) {
                        case 0 -> nums.add("07" + (3 + rnd.nextInt(7)) + String.format("%08d", rnd.nextInt(100_000_000)).substring(0, 8));
                        case 1 -> nums.add("0" + (1 + rnd.nextInt(6)) + String.format("%07d", rnd.nextInt(10_000_000)));   // landline
                        case 2 -> nums.add("+9647509999999");
                        case 3 -> nums.add("garbage" + rnd.nextInt(10));
                        default -> nums.add("+4479" + String.format("%08d", rnd.nextInt(100_000_000)));
                    }
                }
                book.add(new DeviceContact(nums));
            }
            Prepared p = ContactRules.prepareUpload(book, PrepareOptions.of("IQ", PhoneParser.INSTANCE).withOwn(own).withLimits(null, null, 7));
            assertThat(p.numbers()).doesNotHaveDuplicates().isSorted().doesNotContain(own);
            Set<String> all = new HashSet<>();
            for (String num : p.numbers()) {
                ParsedNumber parsed = PhoneParser.INSTANCE.parse(num, "IQ");
                assertThat(parsed).as(num).isNotNull();
                assertThat(parsed.mobile()).as(num).isTrue();
                assertThat(parsed.e164()).isEqualTo(num);
            }
            for (List<String> batch : p.batches()) {
                assertThat(batch.size()).isBetween(1, 7);
                all.addAll(batch);
            }
            assertThat(all).containsExactlyInAnyOrderElementsOf(p.numbers());
            assertThat(p.entries()).hasSize(p.numbers().size());
            for (int i = 0; i < p.numbers().size(); i++) assertThat(p.entries().get(i).e164()).isEqualTo(p.numbers().get(i));
            PrepareStats s = p.stats();
            assertThat(s.numbersSeen()).isEqualTo(s.invalid() + s.landline() + s.own() + s.duplicate() + s.unique());
        }
    }

    @Test
    void prepareUploadCaps() {
        List<DeviceContact> book = new ArrayList<>();
        for (int i = 0; i < 10; i++) book.add(c("+4479110000" + String.format("%02d", i)));
        Prepared p = ContactRules.prepareUpload(book, PrepareOptions.of("IQ", PhoneParser.INSTANCE).withLimits(4, null, 3));
        assertThat(p.stats().overCap()).isEqualTo(6);
        assertThat(p.stats().considered()).isEqualTo(4);
        assertThat(p.stats().contacts()).isEqualTo(10);
        assertThat(p.batches()).hasSize(2);
        assertThat(ContactRules.chunk(List.of(1, 2, 3), 0)).hasSize(3);       // size 0 behaves like 1
        assertThat(ContactRules.chunk(List.of(), 5)).isEmpty();
    }

    @Test
    void hmacMatchesKnownVectorAndRejectsEmptyPepper() {
        assertThat(ContactRules.hmacNumberHex("+9647501234567", "test-pepper-v1")).isEqualTo("274dcf4c841c7f6c1ae3565f02e0ec6aa075b0df875efcb0814f343a00838d47");
        assertThat(ContactRules.hmacNumberHex("+9647501234567", "test-pepper-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isEqualTo("274dcf4c841c7f6c1ae3565f02e0ec6aa075b0df875efcb0814f343a00838d47");
        assertThatThrownBy(() -> ContactRules.hmacNumber("+9647501234567", "")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void maskNeverShowsMoreThanFourDigits() {
        String m = ContactRules.maskPhone("+9647501234567");
        assertThat(m.chars().filter(Character::isDigit).count()).isEqualTo(4);
        assertThat(m).startsWith("+").endsWith("4567");
    }

    @Test
    void minorsAreNeverDiscoverableByNumber() {
        for (Discoverability d : Discoverability.values()) {
            assertThat(ContactRules.defaultDiscoverability(SignupRules.AgeGroup.MINOR, d)).isEqualTo(Discoverability.NOBODY);
        }
    }

    @Test
    void enumerationNeedsFiftyNumbers() {
        List<String> seq = new ArrayList<>();
        for (int i = 0; i < 49; i++) seq.add("+" + (9647501000000L + i));
        assertThat(ContactRules.looksLikeEnumeration(seq)).isFalse();
        seq.add("+9647501000049");
        assertThat(ContactRules.looksLikeEnumeration(seq)).isTrue();
        assertThat(ContactRules.looksLikeEnumeration(List.of("+12", "+13"), 0)).isFalse();   // short numbers are ignored
    }
}
