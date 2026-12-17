package ch.stefanjucker.refereecoach.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.stefanjucker.refereecoach.domain.BasketplanGame;
import ch.stefanjucker.refereecoach.domain.User;
import ch.stefanjucker.refereecoach.domain.VideoReport;
import ch.stefanjucker.refereecoach.domain.repository.VideoReportRepository;
import ch.stefanjucker.refereecoach.dto.Reportee;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;

import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.List;

class ExportServiceTest {

    private final VideoReportRepository videoReportRepository = mock(VideoReportRepository.class);
    private final ExportService exportService = new ExportService(videoReportRepository);

    @Test
    void export_pointsToKeepAndImprove() throws IOException {
        // report of version 1 (without scores) comes last
        when(videoReportRepository.findAll(any(Sort.class))).thenReturn(List.of(
                report(3, "keep", "x".repeat(1024)),
                report(1, "old keep", null)));

        var file = exportService.export();

        try (var wb = new XSSFWorkbook(Files.newInputStream(file.toPath()))) {
            var sheet = wb.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(13).getStringCellValue()).isEqualTo("Points to Keep");
            assertThat(sheet.getRow(0).getCell(14).getStringCellValue()).isEqualTo("Points to Improve");

            assertThat(sheet.getRow(1).getCell(12).getNumericCellValue()).isEqualTo(7.0);
            assertThat(sheet.getRow(1).getCell(13).getStringCellValue()).isEqualTo("keep");
            assertThat(sheet.getRow(1).getCell(13).getCellStyle().getWrapText()).isTrue();
            assertThat(sheet.getRow(1).getCell(14).getStringCellValue())
                    .isEqualTo("x".repeat(ExportService.MAX_COMMENT_LENGTH));

            assertThat(sheet.getRow(2).getCell(12)).isNull();
            assertThat(sheet.getRow(2).getCell(13).getStringCellValue()).isEqualTo("old keep");
            assertThat(sheet.getRow(2).getCell(14).getStringCellValue()).isEmpty();

            assertThat(sheet.getColumnWidth(13)).isEqualTo(60 * 256);
            assertThat(sheet.getColumnWidth(14)).isEqualTo(60 * 256);
        } finally {
            Files.delete(file.toPath());
        }
    }

    private static VideoReport report(int version, String pointsToKeep, String pointsToImprove) {
        var user = new User();
        user.setName("Name");

        var game = new BasketplanGame();
        game.setDate(LocalDate.of(2026, 1, 15));
        game.setGameNumber("26-00001");
        game.setReferee1(user);

        var report = new VideoReport();
        report.setCoach(user);
        report.setReportee(Reportee.FIRST_REFEREE);
        report.setBasketplanGame(game);
        report.setVersion(version);
        report.setPointsToKeepComment(pointsToKeep);
        report.setPointsToImproveComment(pointsToImprove);
        return report;
    }

}
