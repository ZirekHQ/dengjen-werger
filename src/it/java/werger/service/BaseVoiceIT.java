package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.domain.BaseVoice;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.ports.SynthesisError;
import werger.ports.VoiceCatalogue;

class BaseVoiceIT {
    private ItFixture db;
    private PackEntryRepo entries;
    private PackEntryService service;
    private String language;

    @BeforeEach
    void connect() {
        db = ItFixture.open("base-voice-it");
        entries = new PackEntryRepo(db.jdbc());
        service = new PackEntryService(
                entries, new AccountGuard(new UserRepo(db.jdbc()), db.transactions()), Clock.systemUTC());
        language = db.newLanguage();
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private User user(Role role) {
        return new User(
                db.newUser(),
                "unused",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private User volunteer(Role role) {
        User user = user(role);
        service.acceptTerms(user, "my own speech", new Credit.None());
        return user;
    }

    private void makeSpeaker(User user) {
        service.save(
                user,
                new PackEntry.Sound(
                        UUID.randomUUID(),
                        language,
                        user.id(),
                        Instant.EPOCH,
                        Optional.empty(),
                        "a",
                        SoundClass.VOWEL,
                        "av"));
    }

    @Test
    void theChosenVoiceIsStoredAndMakesNobodyASpeaker() {
        assertThat(entries.baseVoice(language)).isEmpty();

        assertThat(service.chooseBaseVoice(volunteer(Role.CONTRIBUTOR), language, "fa-voice"))
                .isEqualTo(Result.ok(null));

        assertThat(entries.baseVoice(language)).contains("fa-voice");
        assertThat(entries.hasSpeaker(language)).isFalse();
    }

    @Test
    void onceThereIsASpeakerOnlySpeakersAndMaintainersChoose() {
        User speaker = volunteer(Role.CONTRIBUTOR);
        makeSpeaker(speaker);

        assertThat(service.chooseBaseVoice(volunteer(Role.CONTRIBUTOR), language, "fa-voice"))
                .isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(entries.baseVoice(language)).isEmpty();
        for (User allowed : List.of(speaker, volunteer(Role.MAINTAINER))) {
            assertThat(service.chooseBaseVoice(allowed, language, "ar-voice")).isEqualTo(Result.ok(null));
        }
        assertThat(entries.baseVoice(language)).contains("ar-voice");
    }

    @Test
    void whileTheEngineIsDownEntriesStillSaveAndList() {
        var down = new SynthesisError.Unavailable("UNAVAILABLE");
        var voices = new BaseVoiceService(entries, service, new DownCatalogue(down), (_, _) -> Result.err(down));
        entries.setBaseVoice(language, "fa-voice");
        var speechless = Result.err(new BaseVoiceError.Speechless(down));
        assertThat((Object) voices.choices(language)).isEqualTo(speechless);
        assertThat((Object) voices.speak(language, List.of("a"))).isEqualTo(speechless);

        makeSpeaker(volunteer(Role.CONTRIBUTOR));

        assertThat(service.list(language)).hasSize(1);
    }

    private record DownCatalogue(SynthesisError down) implements VoiceCatalogue {
        @Override
        public Result<SynthesisError, List<BaseVoice>> voices() {
            return Result.err(down);
        }

        @Override
        public Result<SynthesisError, Optional<BaseVoice>> voice(String key) {
            return Result.err(down);
        }
    }

    @Test
    void choosingNeedsTheTermsAndAKnownLanguage() {
        assertThat(service.chooseBaseVoice(user(Role.CONTRIBUTOR), language, "fa-voice"))
                .isEqualTo(Result.err(new EntryError.TermsMissing()));
        assertThat(service.chooseBaseVoice(volunteer(Role.CONTRIBUTOR), "no-such", "fa-voice"))
                .isEqualTo(Result.err(new EntryError.NotFound()));
        assertThat(entries.hasLanguage(language)).isTrue();
        assertThat(entries.hasLanguage("no-such")).isFalse();
    }
}
