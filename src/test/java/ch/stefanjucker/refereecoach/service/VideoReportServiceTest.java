package ch.stefanjucker.refereecoach.service;

import static ch.stefanjucker.refereecoach.Fixtures.videoComment;
import static ch.stefanjucker.refereecoach.Fixtures.videoReport;
import static ch.stefanjucker.refereecoach.dto.Reportee.FIRST_REFEREE;
import static ch.stefanjucker.refereecoach.dto.Reportee.SECOND_REFEREE;
import static ch.stefanjucker.refereecoach.dto.Reportee.THIRD_REFEREE;
import static ch.stefanjucker.refereecoach.dto.UserRole.REFEREE_COACH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT;

import ch.stefanjucker.refereecoach.AbstractIntegrationTest;
import ch.stefanjucker.refereecoach.domain.repository.TagsRepository;
import ch.stefanjucker.refereecoach.dto.BasketplanGameDTO;
import ch.stefanjucker.refereecoach.dto.Reportee;
import ch.stefanjucker.refereecoach.dto.TagDTO;
import ch.stefanjucker.refereecoach.dto.VideoCommentDTO;
import ch.stefanjucker.refereecoach.dto.VideoReportDTO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

class VideoReportServiceTest extends AbstractIntegrationTest {

    @Autowired
    private VideoReportService videoReportService;
    @Autowired
    private JavaMailSender javaMailSender;
    @Autowired
    private BasketplanService basketplanService;
    @Autowired
    private TagsRepository tagsRepository;

    @Test
    void sendReminderEmails() {
        // given
        var videoReport = videoReport("1", coach1, referee1, referee2, referee3, SECOND_REFEREE);
        videoReport.setFinished(true);
        videoReport.setFinishedAt(LocalDateTime.now().minusDays(3).minusHours(1));
        videoReport.setReminderSent(false);
        videoReportRepository.save(videoReport);
        videoCommentRepository.save(videoComment("1", true));

        // when
        videoReportService.sendReminderEmails();

        // then
        assertThat(videoReportRepository.findById("1")).hasValueSatisfying(vr -> assertThat(vr.isReminderSent()).isTrue());

        var captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender, atLeastOnce()).send(captor.capture());
        assertThat(captor.getValue()).satisfies(simpleMailMessage -> {
            assertThat(simpleMailMessage.getTo()).contains(referee2.getEmail());
            assertThat(simpleMailMessage.getSubject()).isEqualTo("[Referee Coach] Reminder Required Replies");
            assertThat(simpleMailMessage.getText()).isEqualToIgnoringNewLines(
                    """
                            Hi Balletta Davide
                            
                            This is a reminder that you have not yet replied to all important comments.
                            Please visit: https://app.referee-coach.ch/#/discuss/1
                            """);
        });
    }

    @Test
    void updateMissingScores() {
        // given
        var videoReport = videoReport("1", "22-00249", LocalDate.of(2022, 10, 1), coach1, referee1, referee2, referee3, SECOND_REFEREE);
        videoReport.setFinished(true);
        videoReport.getBasketplanGame().setResult("? - ?");
        videoReportRepository.save(videoReport);

        // when
        videoReportService.updateMissingScores();

        // then
        assertThat(videoReportRepository.findById("1")).hasValueSatisfying(vr -> assertThat(vr.getBasketplanGame().getResult()).isEqualTo("82 - 98"));
    }

    @Test
    void createRejectsSelfReport() {
        // given a referee-coach that is part of the referee crew of the game they want to coach
        var refereeCoach = userRepository.findByName(referee2.getName()).orElseThrow();
        refereeCoach.setRole(REFEREE_COACH);
        var coach = userRepository.save(refereeCoach);
        var game = basketplanService.findGameByNumber("22-00249").orElseThrow();
        var ownReportee = reporteeOf(game, coach.getId());

        // when / then
        assertThatThrownBy(() -> videoReportService.create(game.gameNumber(), game.youtubeId(), ownReportee, coach))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not allowed to create a report about themselves");
        assertThat(videoReportRepository.findAll()).isEmpty();

        // coaching one of the other referees of the same game is still allowed
        var otherReportee = Arrays.stream(Reportee.values()).filter(r -> r != ownReportee).findFirst().orElseThrow();
        assertThat(videoReportService.create(game.gameNumber(), game.youtubeId(), otherReportee, coach)).isNotNull();
        assertThat(videoReportRepository.findAll()).hasSize(1);
    }

    @Test
    void copyRejectsSelfReport() {
        // given a report of a referee-coach who is themselves the second referee of that game
        videoReportRepository.save(videoReport("1", refereeCoach1, referee1, refereeCoach1, referee3, FIRST_REFEREE));

        // when / then
        assertThatThrownBy(() -> videoReportService.copy("1", SECOND_REFEREE, refereeCoach1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not allowed to create a report about themselves");
        assertThat(videoReportRepository.findAll()).hasSize(1);

        // copying to one of the other referees of the same game is still allowed
        assertThat(videoReportService.copy("1", THIRD_REFEREE, refereeCoach1)).isNotNull();
        assertThat(videoReportRepository.findAll()).hasSize(2);
    }

    @Test
    void updateDoesNotOverwriteTagNames() {
        // given a report and a client that still holds an outdated name of a tag
        var game = basketplanService.findGameByNumber("22-00249").orElseThrow();
        var dto = videoReportService.create(game.gameNumber(), game.youtubeId(), FIRST_REFEREE, coach1);
        var tag = tagsRepository.findAll().getFirst();
        var staleComment = new VideoCommentDTO(null, 42, "comment", false, List.of(), Set.of(new TagDTO(tag.getId(), "STALE NAME")));

        // when
        var updated = videoReportService.update(dto.id(), withComments(dto, List.of(staleComment)), coach1);

        // then the tag is linked, but its name is untouched
        assertThat(updated.videoComments().getFirst().tags()).containsExactly(new TagDTO(tag.getId(), tag.getName()));
        assertThat(tagsRepository.findById(tag.getId())).hasValueSatisfying(t -> assertThat(t.getName()).isEqualTo(tag.getName()));
    }

    @Test
    void updateRejectsCommentsOfOtherReport() {
        // given a report of another coach with a comment
        var game = basketplanService.findGameByNumber("22-00249").orElseThrow();
        var otherReport = videoReportService.create(game.gameNumber(), game.youtubeId(), SECOND_REFEREE, coach2);
        var otherComment = new VideoCommentDTO(null, 42, "other comment", false, List.of(), Set.of());
        var otherCommentId = videoReportService.update(otherReport.id(), withComments(otherReport, List.of(otherComment)), coach2)
                                               .videoComments().getFirst().id();
        var ownReport = videoReportService.create(game.gameNumber(), game.youtubeId(), FIRST_REFEREE, coach1);
        var hijackedComment = new VideoCommentDTO(otherCommentId, 42, "hijacked", false, List.of(), Set.of());

        // when / then the comment of the other report is rejected, even if the body points to the other report
        assertThatThrownBy(() -> videoReportService.update(ownReport.id(), withComments(ownReport, List.of(hijackedComment)), coach1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not allowed to update this video-comment");
        var ownReportWithOtherId = withComments(otherReport, List.of(hijackedComment));
        assertThatThrownBy(() -> videoReportService.update(ownReport.id(), ownReportWithOtherId, coach1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not allowed to update this video-comment");
        assertThat(videoCommentRepository.findById(otherCommentId)).hasValueSatisfying(c -> {
            assertThat(c.getComment()).isEqualTo("other comment");
            assertThat(c.getVideoReportId()).isEqualTo(otherReport.id());
        });
    }

    private static VideoReportDTO withComments(VideoReportDTO dto, List<VideoCommentDTO> videoComments) {
        return new VideoReportDTO(dto.id(), dto.basketplanGame(), dto.coach(), dto.reportee(), dto.general(), dto.image(), dto.fitness(),
                                  dto.mechanics(), dto.fouls(), dto.violations(), dto.gameManagement(), dto.pointsToKeepComment(),
                                  dto.pointsToImproveComment(), videoComments, dto.otherReportees(), dto.finished(), dto.version());
    }

    @Test
    void coachPartOfCrew() {
        // given a report of a coach that is not part of the referee crew
        videoReportRepository.save(videoReport("1", coach1, referee1, referee2, referee3, FIRST_REFEREE));
        // and a report of a referee-coach that is the second referee of that same game
        videoReportRepository.save(videoReport("2", refereeCoach1, referee1, refereeCoach1, referee3, FIRST_REFEREE));

        // then
        assertThat(videoReportService.find("1")).hasValueSatisfying(dto -> assertThat(dto.isCoachPartOfCrew()).isFalse());
        assertThat(videoReportService.find("2")).hasValueSatisfying(dto -> assertThat(dto.isCoachPartOfCrew()).isTrue());
    }

    @Test
    void copyVideoComment() {
        // given two unfinished reports of the same coach for the same game
        videoReportRepository.save(videoReport("1", coach1, referee1, referee2, referee3, FIRST_REFEREE));
        videoReportRepository.save(videoReport("2", coach1, referee1, referee2, referee3, SECOND_REFEREE));
        var source = videoCommentRepository.save(videoComment("1", true));

        // when
        videoReportService.copyVideoComment(source.getId(), SECOND_REFEREE, coach1);

        // then
        assertThat(videoCommentRepository.findByVideoReportId("2")).singleElement().satisfies(copy -> {
            assertThat(copy.getId()).isNotEqualTo(source.getId());
            assertThat(copy.getComment()).isEqualTo(source.getComment());
            assertThat(copy.getTimestamp()).isEqualTo(source.getTimestamp());
            assertThat(copy.isRequiresReply()).isTrue();
        });

        // copying the same comment again is rejected
        assertThatThrownBy(() -> videoReportService.copyVideoComment(source.getId(), SECOND_REFEREE, coach1))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(CONFLICT));
        assertThat(videoCommentRepository.findByVideoReportId("2")).hasSize(1);
    }

    @Test
    void copyVideoCommentRejectsFinishedReport() {
        // given
        videoReportRepository.save(videoReport("1", coach1, referee1, referee2, referee3, FIRST_REFEREE));
        var finished = videoReport("2", coach1, referee1, referee2, referee3, SECOND_REFEREE);
        finished.setFinished(true);
        videoReportRepository.save(finished);

        // finished reports are not offered as copy target
        assertThat(videoReportService.find("1")).hasValueSatisfying(dto -> assertThat(dto.otherReportees()).isEmpty());

        var source = videoCommentRepository.save(videoComment("1", false));

        // when / then
        assertThatThrownBy(() -> videoReportService.copyVideoComment(source.getId(), SECOND_REFEREE, coach1))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(NOT_FOUND));
        assertThat(videoCommentRepository.findByVideoReportId("2")).isEmpty();
    }

    @Test
    void copyVideoCommentRejectsAmbiguousTarget() {
        // given two unfinished reports for the second referee
        videoReportRepository.save(videoReport("1", coach1, referee1, referee2, referee3, FIRST_REFEREE));
        videoReportRepository.save(videoReport("2", coach1, referee1, referee2, referee3, SECOND_REFEREE));
        videoReportRepository.save(videoReport("3", coach1, referee1, referee2, referee3, SECOND_REFEREE));
        var source = videoCommentRepository.save(videoComment("1", false));

        // when / then
        assertThatThrownBy(() -> videoReportService.copyVideoComment(source.getId(), SECOND_REFEREE, coach1))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(UNPROCESSABLE_CONTENT));
        assertThat(videoCommentRepository.findByVideoReportId("2")).isEmpty();
        assertThat(videoCommentRepository.findByVideoReportId("3")).isEmpty();
    }

    @Test
    void copyVideoCommentRejectsForeignComment() {
        // given a comment in a report of another coach
        videoReportRepository.save(videoReport("1", coach2, referee1, referee2, referee3, FIRST_REFEREE));
        videoReportRepository.save(videoReport("2", coach1, referee1, referee2, referee3, SECOND_REFEREE));
        var source = videoCommentRepository.save(videoComment("1", false));

        // when / then
        assertThatThrownBy(() -> videoReportService.copyVideoComment(source.getId(), SECOND_REFEREE, coach1))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(FORBIDDEN));
        assertThat(videoCommentRepository.findByVideoReportId("2")).isEmpty();
    }

    private static Reportee reporteeOf(BasketplanGameDTO game, Long refereeId) {
        if (game.referee1() != null && game.referee1().id().equals(refereeId)) {
            return FIRST_REFEREE;
        } else if (game.referee2() != null && game.referee2().id().equals(refereeId)) {
            return SECOND_REFEREE;
        } else if (game.referee3() != null && game.referee3().id().equals(refereeId)) {
            return THIRD_REFEREE;
        }
        throw new IllegalArgumentException("referee %s is not part of the crew of %s".formatted(refereeId, game.gameNumber()));
    }
}
