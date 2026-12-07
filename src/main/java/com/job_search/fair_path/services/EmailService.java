package com.job_search.fair_path.services;

import java.text.NumberFormat;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

@Service
public class EmailService {
    // Autowired used to inject instance of java mail sender into the mailsender
    // field
    @Autowired
    private JavaMailSender emailSender;

    @org.springframework.beans.factory.annotation.Value("${spring.mail.username}")
    private String sender;

    @Autowired
    private Clock clock;

    @org.springframework.beans.factory.annotation.Value("${fairpath.daily-job-match.stale-posting-age}")
    private Duration stalePostingAge;

    public void sendDailyJobMatchConfirmation(String to, String name, String settingsUrl,
            DailyMatchCriteria criteria) throws MessagingException {
        sendDailyJobMatch(to, "Daily Job Match is on", """
                <p>Hi %s,</p>
                <p>Your digest starts with the next daily catalog cycle.</p>
                <p>Minimum salary: %s</p>
                <p>Location: %s</p>
                %s
                """.formatted(escape(name),
                criteria.salary().isEmpty() ? "Any" : escape(criteria.salary()),
                criteria.location().isEmpty() ? "Any" : escape(criteria.location()) + " within " + criteria.radiusMiles() + " miles",
                settingsLink(settingsUrl)));
    }

    public void sendDailyJobMatchDigest(String to, String name, String settingsUrl,
            List<DailyMatchInventory.Match> matches) throws MessagingException {
        StringBuilder body = new StringBuilder("<p>Hi ").append(escape(name)).append(",</p>");
        if (matches.isEmpty()) {
            body.append("<p>No matching jobs found today.</p>");
        } else {
            body.append("<p>Here are today's job matches.</p><ul>");
            var currency = NumberFormat.getCurrencyInstance(Locale.US);
            currency.setMaximumFractionDigits(0);
            var staleBefore = clock.instant().minus(stalePostingAge);
            for (var job : matches) {
                body.append("<li><strong>").append(escape(job.title())).append("</strong> · ")
                        .append(escape(job.company())).append(" · ").append(escape(job.location()));
                if (job.salaryMin() != null || job.salaryMax() != null) {
                    body.append(" · ");
                    if (job.salaryMin() != null) body.append(currency.format(job.salaryMin()));
                    if (job.salaryMin() != null && job.salaryMax() != null) body.append("–");
                    if (job.salaryMax() != null) body.append(currency.format(job.salaryMax()));
                }
                body.append(" · Fit: ").append(job.score()).append("/100 · <a href='")
                        .append(escape(job.url())).append("'>View job</a><br>");
                if (job.postedAt().isBefore(staleBefore)) {
                    body.append("<strong>Posted more than ").append(stalePostingAge.toDays())
                            .append(" days ago.</strong> Check the original listing to confirm it is still open.<br>");
                }
                body.append("<a href='https://www.adzuna.com/' style='display:inline-block;width:116px;height:23px'>Adzuna</a></li>");
            }
            body.append("</ul>");
        }
        String searchUrl = settingsUrl.substring(0, settingsUrl.lastIndexOf('/')) + "/search-results";
        body.append("<p><a href='").append(escape(searchUrl)).append("'>Search more jobs on FairPath</a></p>")
                .append(settingsLink(settingsUrl));
        sendDailyJobMatch(to, "Daily Job Match", body.toString());
    }

    private String settingsLink(String settingsUrl) {
        return "<p><a href='" + escape(settingsUrl) + "'>Manage Daily Job Match</a></p>";
    }

    private String escape(String value) {
        return HtmlUtils.htmlEscape(value);
    }

    private void sendDailyJobMatch(String to, String subject, String content) throws MessagingException {
        MimeMessage message = emailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, "UTF-8");
        helper.setFrom(sender);
        helper.setTo(to);
        helper.setSubject(subject);
        helper.setText(content, true);
        emailSender.send(message);
    }

    public void sendDeletionStarted(String to) throws MessagingException {
        MimeMessage message = emailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message);
        helper.setFrom(sender);
        helper.setTo(to);
        helper.setSubject("FairPath account deletion started");
        helper.setText("Your FairPath account is being deleted.");
        emailSender.send(message);
    }

    public void sendEmail(String to, String subject, String text) throws MessagingException {
        MimeMessage message = emailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true);

        helper.setTo(to);
        // the boolean parameter as true indicate the message will be multi part which
        // will allow for attachment and html content
        // and thats helpful when designing verification email itself
        helper.setSubject(subject);
        // using html to get a nice email design if you want regualr email format set it
        // to false
        helper.setText(text, true);

        emailSender.send(message);
    }
}