package ch.stefanjucker.refereecoach.service;

import static ch.stefanjucker.refereecoach.domain.VideoComment.COMMENT_MAX_LENGTH;
import static ch.stefanjucker.refereecoach.domain.VideoReport.CURRENT_VERSION;
import static ch.stefanjucker.refereecoach.util.DateUtil.now;
import static java.util.Comparator.comparing;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static org.apache.commons.lang3.StringUtils.abbreviate;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT;

import ch.stefanjucker.refereecoach.configuration.RefereeCoachProperties;
import ch.stefanjucker.refereecoach.domain.Tags;
import ch.stefanjucker.refereecoach.domain.User;
import ch.stefanjucker.refereecoach.domain.VideoComment;
import ch.stefanjucker.refereecoach.domain.VideoCommentReply;
import ch.stefanjucker.refereecoach.domain.VideoReport;
import ch.stefanjucker.refereecoach.domain.repository.TagsRepository;
import ch.stefanjucker.refereecoach.domain.repository.VideoCommentReplyRepository;
import ch.stefanjucker.refereecoach.domain.repository.VideoCommentRepository;
import ch.stefanjucker.refereecoach.domain.repository.VideoReportRepository;
import ch.stefanjucker.refereecoach.dto.CreateRepliesDTO;
import ch.stefanjucker.refereecoach.dto.Reportee;
import ch.stefanjucker.refereecoach.dto.TagDTO;
import ch.stefanjucker.refereecoach.dto.UserRole;
import ch.stefanjucker.refereecoach.dto.VideoCommentDTO;
import ch.stefanjucker.refereecoach.dto.VideoReportDTO;
import ch.stefanjucker.refereecoach.dto.VideoReportDiscussionDTO;
import ch.stefanjucker.refereecoach.mapper.DTOMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.env.Environment;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import jakarta.transaction.Transactional;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

@Slf4j
@Service
public class VideoReportService {

    private static final DTOMapper DTO_MAPPER = DTOMapper.INSTANCE;

    private final VideoReportRepository videoReportRepository;
    private final VideoCommentRepository videoCommentRepository;
    private final VideoCommentReplyRepository videoCommentReplyRepository;
    private final TagsRepository tagsRepository;
    private final BasketplanService basketplanService;
    private final JavaMailSender mailSender;
    private final RefereeCoachProperties properties;
    private final Environment environment;

    public VideoReportService(VideoReportRepository videoReportRepository,
                              VideoCommentRepository videoCommentRepository,
                              VideoCommentReplyRepository videoCommentReplyRepository,
                              TagsRepository tagsRepository,
                              BasketplanService basketplanService,
                              JavaMailSender mailSender,
                              RefereeCoachProperties properties,
                              Environment environment) {
        this.videoReportRepository = videoReportRepository;
        this.videoCommentRepository = videoCommentRepository;
        this.videoCommentReplyRepository = videoCommentReplyRepository;
        this.tagsRepository = tagsRepository;
        this.basketplanService = basketplanService;
        this.mailSender = mailSender;
        this.properties = properties;
        this.environment = environment;
    }

    public VideoReportDTO create(String gameNumber, String youtubeId, Reportee reportee, User user) {
        if (!user.isCoach() && !user.isRefereeCoach()) {
            throw new IllegalStateException("user %s is not a coach!".formatted(user));
        }
        var game = basketplanService.findGameByNumber(gameNumber).orElseThrow();

        var videoReport = new VideoReport();
        videoReport.setId(getUuid());
        var basketplanGame = DTO_MAPPER.fromDTO(game);
        basketplanGame.setYoutubeId(youtubeId); // either coming from Basketplan or manually entered by user
        videoReport.setBasketplanGame(basketplanGame);
        videoReport.setReportee(reportee);
        videoReport.setCoach(user);
        videoReport.setFinished(false);
        videoReport.setVersion(CURRENT_VERSION);
        assertNotSelfReport(videoReport);

        return DTO_MAPPER.toDTO(videoReportRepository.save(videoReport), List.of(), getOtherReportees(videoReport));
    }

    /**
     * A coach must not report on themselves, which can happen for a {@link UserRole#REFEREE_COACH} that is part of the
     * referee crew of the game being coached.
     */
    private void assertNotSelfReport(VideoReport videoReport) {
        var referee = videoReport.relevantReferee();
        var coach = videoReport.getCoach();
        if (referee != null && Objects.equals(referee.getId(), coach.getId())) {
            log.error("user {} tried to create a report about themselves ({})", coach, videoReport.getReportee());
            throw new IllegalStateException("user %s is not allowed to create a report about themselves!".formatted(coach));
        }
    }

    private List<Reportee> getOtherReportees(VideoReport videoReport) {
        return videoReportRepository.findByBasketplanGameGameNumberAndCoachId(videoReport.getBasketplanGame().getGameNumber(),
                                                                              videoReport.getCoach().getId())
                                    .stream()
                                    .filter(other -> !other.isFinished()) // only unfinished reports can receive copied comments
                                    .map(VideoReport::getReportee)
                                    .filter(reportee -> reportee != videoReport.getReportee())
                                    .distinct()
                                    .toList();
    }

    public VideoReportDTO copy(String sourceId, Reportee reportee, User coach) {
        var source = videoReportRepository.findById(sourceId).orElseThrow();

        var copy = DTO_MAPPER.copy(source);
        copy.setId(getUuid());
        copy.setCoach(coach);
        copy.setReportee(reportee);
        copy.setFinished(false);
        assertNotSelfReport(copy);
        var newVideoReport = videoReportRepository.save(copy);

        var newComments = videoCommentRepository.saveAll(videoCommentRepository.findByVideoReportId(sourceId).stream()
                                                                               .map(DTO_MAPPER::copy)
                                                                               .peek(commentCopy -> commentCopy.setVideoReportId(newVideoReport.getId()))
                                                                               .toList())
                                                .stream()
                                                .map(DTO_MAPPER::toDTO)
                                                .toList();

        return DTO_MAPPER.toDTO(newVideoReport, newComments, getOtherReportees(newVideoReport));
    }

    @Transactional
    public void copyVideoComment(Long sourceId, Reportee reportee, User coach) {
        var source = videoCommentRepository.findById(sourceId)
                                           .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "video-comment not found: " + sourceId));
        var sourceReport = videoReportRepository.findById(source.getVideoReportId()).orElseThrow();
        if (!Objects.equals(sourceReport.getCoach().getId(), coach.getId())) {
            log.error("user {} tried to copy video-comment {} of video-report {} that does not belong to them", coach, source, sourceReport);
            throw new ResponseStatusException(FORBIDDEN, "user is not allowed to copy this video-comment!");
        }

        var targets = videoReportRepository.findByBasketplanGameGameNumberAndCoachId(sourceReport.getBasketplanGame().getGameNumber(), coach.getId())
                                           .stream()
                                           .filter(videoReport -> videoReport.getReportee() == reportee)
                                           .filter(videoReport -> !videoReport.isFinished())
                                           .filter(videoReport -> !videoReport.getId().equals(sourceReport.getId()))
                                           .toList();
        if (targets.isEmpty()) {
            throw new ResponseStatusException(NOT_FOUND, "no unfinished video-report found for %s".formatted(reportee));
        }
        if (targets.size() > 1) {
            throw new ResponseStatusException(UNPROCESSABLE_CONTENT, "multiple unfinished video-reports found for %s".formatted(reportee));
        }
        var target = targets.getFirst();
        assertNotSelfReport(target);

        var alreadyCopied = videoCommentRepository.findByVideoReportId(target.getId()).stream()
                                                  .anyMatch(existing -> Objects.equals(existing.getTimestamp(), source.getTimestamp())
                                                          && Objects.equals(existing.getComment(), source.getComment()));
        if (alreadyCopied) {
            throw new ResponseStatusException(CONFLICT, "video-comment %s already exists in video-report %s".formatted(sourceId, target.getId()));
        }

        var copy = DTO_MAPPER.copy(source);
        copy.setVideoReportId(target.getId());
        videoCommentRepository.save(copy);
    }

    private String getUuid() {
        String uuid;
        do {
            // insecure is good enough for this use-case
            uuid = RandomStringUtils.insecure().nextAlphabetic(10);
        } while (videoReportRepository.existsById(uuid));

        return uuid;
    }

    @Transactional
    public VideoReportDTO update(String id, VideoReportDTO dto, User coach) {
        var videoReport = videoReportRepository.findById(id).orElseThrow();
        if (!videoReport.getCoach().getEmail().equals(coach.getEmail())) {
            log.error("user {} tried to update video-report {} that does not belong to them", coach, videoReport);
            throw new IllegalStateException("user is not allowed to update this video-report!");
        }

        if (videoReport.isFinished()) {
            log.error("user {} tried to update video-report {} that is already finished", coach, videoReport);
            throw new IllegalStateException("user is not allowed to update already finished video-report!");
        }

        DTO_MAPPER.update(dto, videoReport);
        videoReport = videoReportRepository.save(videoReport);
        Set<Long> existingVideoCommentIds = videoCommentRepository.findByVideoReportId(id).stream()
                                                                  .map(VideoComment::getId)
                                                                  .collect(toCollection(HashSet::new));

        // resolve tags from the DB so stale names sent by the client are never written back (one query for all comments)
        Map<Long, Tags> tagsById = tagsRepository.findAllById(dto.videoComments().stream()
                                                                 .flatMap(videoCommentDTO -> videoCommentDTO.tags().stream())
                                                                 .map(TagDTO::id)
                                                                 .collect(toSet()))
                                                 .stream()
                                                 .collect(toMap(Tags::getId, identity()));

        List<VideoCommentDTO> comments = new ArrayList<>();
        for (var videoCommentDTO : dto.videoComments()) {
            // only comments of this report may be updated, new comments must not carry an id
            if (videoCommentDTO.id() != null && !existingVideoCommentIds.contains(videoCommentDTO.id())) {
                log.error("user {} tried to update video-comment {} that does not belong to video-report {}", coach, videoCommentDTO.id(), id);
                throw new IllegalStateException("user is not allowed to update this video-comment!");
            }
            var videoComment = DTO_MAPPER.fromDTO(videoCommentDTO, id);
            videoComment.setTags(videoCommentDTO.tags().stream()
                                                .map(tag -> tagsById.get(tag.id()))
                                                .filter(Objects::nonNull)
                                                .collect(toCollection(HashSet::new)));
            videoComment = videoCommentRepository.save(videoComment);
            comments.add(DTO_MAPPER.toDTO(videoComment));
            existingVideoCommentIds.remove(videoComment.getId());
        }
        videoCommentRepository.deleteAllById(existingVideoCommentIds);

        if (videoReport.isFinished()) {
            var simpleMessage = new SimpleMailMessage();
            try {
                var referee = videoReport.relevantReferee();
                log.info("finishing {}, send email to {}", videoReport, referee.getEmail());

                simpleMessage.setSubject(dto.isTextOnly() ? "[Referee Coach] New Report" : "[Referee Coach] New Video Report");
                simpleMessage.setFrom(environment.getRequiredProperty("spring.mail.username"));
                simpleMessage.setReplyTo(videoReport.getCoach().getEmail());
                simpleMessage.setBcc(properties.getBccMail());

                if (properties.isOverrideRecipient()) {
                    simpleMessage.setTo(videoReport.getCoach().getEmail());
                    simpleMessage.setSubject(simpleMessage.getSubject() + " (%s)".formatted(referee.getEmail()));
                } else {
                    simpleMessage.setTo(referee.getEmail());
                    // make sure that copy-receiver does not receive mail twice when he is the coach
                    simpleMessage.setCc(Stream.of(videoReport.getCoach().getEmail(), properties.getCcMail())
                                              .distinct()
                                              .toArray(String[]::new));
                }

                if (dto.isTextOnly()) {
                    // text-only report does not video comments discussion
                    simpleMessage.setText(("Hi %s%n%nYour report is ready.%nPlease visit: %s/#/view/%s")
                                                  .formatted(referee.getName(),
                                                             properties.getBaseUrl(),
                                                             dto.id()));

                } else {
                    simpleMessage.setText(("Hi %s%n%nYour video report is ready.%nPlease visit: %s/#/view/%s" +
                            "%nFor discussion of the comments, use the following: %s/#/discuss/%s")
                                                  .formatted(referee.getName(),
                                                             properties.getBaseUrl(),
                                                             dto.id(),
                                                             properties.getBaseUrl(),
                                                             dto.id()));
                }

                mailSender.send(simpleMessage);
            } catch (MailException e) {
                log.error("could not send email to: " + Arrays.toString(simpleMessage.getTo()), e);
            }
        }
        return DTO_MAPPER.toDTO(videoReport, comments, getOtherReportees(videoReport));
    }

    public Optional<VideoReportDTO> find(String id) {

        List<VideoCommentDTO> videoCommentDTOs = new ArrayList<>();
        for (var videoComment : videoCommentRepository.findByVideoReportId(id)) {
            var replies = videoCommentReplyRepository.findByVideoCommentIdOrderByRepliedAt(videoComment.getId());
            videoCommentDTOs.add(DTO_MAPPER.toDTO(videoComment, DTO_MAPPER.toDTO(replies)));
        }

        return videoReportRepository.findById(id)
                                    .map(videoReport -> DTO_MAPPER.toDTO(videoReport, videoCommentDTOs, getOtherReportees(videoReport)));
    }

    public void delete(String id, User coach) {
        // verify, that us is allowed to delete this video report
        var videoReport = videoReportRepository.findById(id).orElseThrow();
        if (coach.isAdmin() || isUnfinishedReportOwnedByUser(videoReport, coach)) {
            videoReportRepository.delete(videoReport);
        } else {
            log.error("user ({}) tried to delete video report ({}), but is not authorized to do so", coach, videoReport);
            throw new IllegalStateException("user is not allowed to delete this video-report!");
        }
    }

    public Optional<VideoReportDiscussionDTO> getVideoReportDiscussion(String videoReportId) {
        return videoReportRepository
                .findById(videoReportId)
                .map(videoReport -> {
                    // all comment timestamps that require a reply from the referee this report belongs to
                    Set<Integer> requiresReply = videoCommentRepository.findByVideoReportId(videoReportId).stream()
                                                                       .filter(VideoComment::isRequiresReply)
                                                                       .map(VideoComment::getTimestamp)
                                                                       .collect(toSet());

                    List<VideoCommentDTO> videoCommentDTOs = new ArrayList<>();
                    for (var videoComment : videoCommentRepository.findVideoCommentsByGameNumberAndCoach(videoReport.getBasketplanGame().getGameNumber(),
                                                                                                         videoReport.getCoach().getId())) {
                        var replies = videoCommentReplyRepository.findByVideoCommentIdOrderByRepliedAt(videoComment.getId());
                        videoCommentDTOs.add(DTO_MAPPER.toDTO(videoComment, DTO_MAPPER.toDTO(replies), requiresReply.contains(videoComment.getTimestamp())));
                    }

                    return new VideoReportDiscussionDTO(videoReport.getId(),
                                                        DTO_MAPPER.toDTO(videoReport.getBasketplanGame()),
                                                        DTO_MAPPER.toDTO(videoReport.getCoach()),
                                                        videoReport.relevantReferee().getName(),
                                                        videoCommentDTOs.stream()
                                                                        .sorted(comparing(VideoCommentDTO::timestamp))
                                                                        .toList());
                })
                .or(() -> {
                    log.error("video report {} not found", videoReportId);
                    return Optional.empty();
                });
    }

    private boolean isUnfinishedReportOwnedByUser(VideoReport videoReport, User coach) {
        return !videoReport.isFinished() && videoReport.getCoach().getEmail().equals(coach.getEmail());
    }

    public void addReplies(User user, String id, CreateRepliesDTO dto) {
        var videoReport = videoReportRepository.findById(id).orElseThrow();

        String repliedBy;
        if (user != null) {
            repliedBy = user.getName();
        } else {
            repliedBy = videoReport.relevantReferee().getName();
        }

        for (var reply : dto.replies()) {
            videoCommentReplyRepository.save(new VideoCommentReply(null, repliedBy, now(), reply.comment(), reply.commentId()));
        }

        boolean newCommentsMade = false;
        for (var newComment : dto.newComments()) {
            if (StringUtils.isNotEmpty(newComment.comment())) {
                videoCommentRepository.save(new VideoComment(null, newComment.timestamp(),
                                                             abbreviate("%s: %s".formatted(repliedBy, newComment.comment()), COMMENT_MAX_LENGTH),
                                                             id, false, new HashSet<>()));
                newCommentsMade = true;
            }
        }

        for (var report : videoReportRepository.findByBasketplanGameGameNumberAndCoachId(videoReport.getBasketplanGame().getGameNumber(),
                                                                                         videoReport.getCoach().getId())) {

            if ((user != null && user.isCoach()) || !report.getId().equals(id)) {
                sendDiscussionEmail(repliedBy, report.relevantReferee(), report.getId(), newCommentsMade);
            }
        }

        if (user == null || !Objects.equals(user.getId(), videoReport.getCoach().getId())) {
            sendDiscussionEmail(repliedBy, videoReport.getCoach(), videoReport.getId(), newCommentsMade);
        }
    }

    private void sendDiscussionEmail(String repliedBy, User recipient, String reportId, boolean newCommentsMade) {
        var simpleMessage = new SimpleMailMessage();
        try {
            simpleMessage.setSubject("[Referee Coach] New Video Report Discussion");
            simpleMessage.setFrom(environment.getRequiredProperty("spring.mail.username"));
            simpleMessage.setBcc(properties.getBccMail());

            if (properties.isOverrideRecipient()) {
                simpleMessage.setTo(properties.getOverrideRecipientMail());
                simpleMessage.setSubject(simpleMessage.getSubject() + " (%s)".formatted(recipient.getEmail()));
            } else {
                simpleMessage.setTo(recipient.getEmail());
            }
            if (newCommentsMade) {
                simpleMessage.setText("Hi %s%n%n%s added new replies to a video report.%nAlso, there are comments for new scenes.%nPlease visit: %s/#/discuss/%s".formatted(
                        recipient.getName(), repliedBy, properties.getBaseUrl(), reportId));
            } else {
                simpleMessage.setText("Hi %s%n%n%s added new replies to a video report.%nPlease visit: %s/#/discuss/%s".formatted(
                        recipient.getName(), repliedBy, properties.getBaseUrl(), reportId));
            }

            log.info("sending email to {}, text: {}", recipient.getEmail(), simpleMessage.getText());

            mailSender.send(simpleMessage);
        } catch (MailException e) {
            log.error("could not send email to: " + Arrays.toString(simpleMessage.getTo()), e);
        }
    }

    public List<TagDTO> getAllAvailableTags() {
        return tagsRepository.findAll().stream()
                             .map(DTO_MAPPER::toDTO)
                             .toList();

    }

    @Transactional
    public void sendReminderEmails() {
        // referee has 72 hours to reply to required comments
        for (var videoReportId : videoReportRepository.findReportIdsWithRequiredReplies(now().minusDays(3))) {
            var videoReport = videoReportRepository.findById(videoReportId).orElseThrow();
            var referee = videoReport.relevantReferee();
            var videoReportDiscussion = getVideoReportDiscussion(videoReportId)
                    .orElseThrow(() -> new IllegalStateException("Video report discussion not found for report ID: " + videoReportId));
            // check if there is a comment that requires a reply for which the relevant referee has not yet replied
            if (videoReportDiscussion.videoComments().stream()
                                     .filter(VideoCommentDTO::requiresReply)
                                     .anyMatch(comment -> comment.replies().stream().noneMatch(reply -> reply.repliedBy().equals(referee.getName())))) {
                sendReminderEmail(referee, videoReportId);
            }
            // mark report as processed, so it will not be processed again
            videoReport.setReminderSent(true);
            videoReportRepository.save(videoReport);
        }
    }

    private void sendReminderEmail(User recipient, String reportId) {
        var simpleMessage = new SimpleMailMessage();
        try {
            simpleMessage.setSubject("[Referee Coach] Reminder Required Replies");
            simpleMessage.setFrom(environment.getRequiredProperty("spring.mail.username"));
            simpleMessage.setBcc(properties.getBccMail());

            if (properties.isOverrideRecipient()) {
                simpleMessage.setTo(properties.getOverrideRecipientMail());
                simpleMessage.setSubject(simpleMessage.getSubject() + " (%s)".formatted(recipient.getEmail()));
            } else {
                simpleMessage.setTo(recipient.getEmail());
                simpleMessage.setCc(properties.getCcMail());
            }

            simpleMessage.setText("Hi %s%n%nThis is a reminder that you have not yet replied to all important comments.%nPlease visit: %s/#/discuss/%s".formatted(
                    recipient.getName(), properties.getBaseUrl(), reportId));

            log.info("sending reminder email to {}, text: {}", recipient.getEmail(), simpleMessage.getText());

            mailSender.send(simpleMessage);
        } catch (MailException e) {
            log.error("could not send reminder email to: " + Arrays.toString(simpleMessage.getTo()), e);
        }
    }

    public void updateMissingScores() {
        for (var videoReport : videoReportRepository.findReportsWithMissingResult().stream()
                                                    // do not make too many calls to Basketplan at once
                                                    .limit(50)
                                                    .toList()) {
            basketplanService.findGameByNumber(videoReport.getBasketplanGame().getGameNumber()).ifPresent(dto -> {
                log.info("update result of video report {} from {} to {}", videoReport.getId(), videoReport.getBasketplanGame().getResult(), dto.result());
                videoReport.getBasketplanGame().setResult(dto.result());
                videoReportRepository.save(videoReport);
            });
        }
    }
}
