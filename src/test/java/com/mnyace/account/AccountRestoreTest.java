package com.mnyace.account;

import com.fasterxml.jackson.databind.JsonNode;
import com.mnyace.auth.AuthIntegrationTestBase;
import com.mnyace.shared.util.AppClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AccountRestoreTest extends AuthIntegrationTestBase {
    @Autowired
    private JdbcTemplate jdbc;

    private String auth;
    private final List<String> created = new ArrayList<>();

    @BeforeEach
    void signInAsAdmin() {
        auth = "Bearer " + accessTokenOf(signInAdmin("X-Forwarded-For", freshIp()));
    }

    @AfterEach
    void removeWhatWasCreated() {
        created.forEach(id -> delete("/api/accounts/" + id, "Authorization", auth));
    }

    @Test
    void aDeletedAccount_isListedSeparately_withItsBankAndDigits() {
        String digits = freshDigits();
        String id = bank("DCB", digits);
        assertThat(delete("/api/accounts/" + id, "Authorization", auth).statusCode()).isEqualTo(200);

        assertThat(ids(get("/api/accounts", "Authorization", auth))).doesNotContain(id);
        HttpResponse<String> deleted = get("/api/accounts?deleted=true", "Authorization", auth);
        assertThat(ids(deleted)).contains(id);
        JsonNode account = find(deleted, id);
        assertThat(account.path("accountSuffix").asText()).isEqualTo(digits);
        assertThat(account.path("bankCode").asText()).isEqualTo("DCB");
        assertThat(ids(get("/api/accounts?deleted=true&type=WALLET", "Authorization", auth))).doesNotContain(id);
        assertThat(ids(get("/api/accounts?deleted=true&type=BANK", "Authorization", auth))).contains(id);
    }

    @Test
    void restoring_bringsBackTheBalanceBankDigitsAndHistory() {
        String digits = freshDigits();
        String id = bank("KOTAK", digits);
        String today = LocalDate.now(AppClock.ZONE).toString();
        HttpResponse<String> income = post("/api/transactions", "{\"date\":\"" + today
                + "\",\"type\":\"INCOME\",\"categoryId\":\"cat-03\",\"accountId\":\"" + id + "\",\"amount\":40}",
                "Authorization", auth);
        assertThat(income.statusCode()).as(income.body()).isEqualTo(200);
        String transactionId = json(income).path("data").path("id").asText();
        delete("/api/accounts/" + id, "Authorization", auth);

        // history keeps its account label while the account is deleted
        JsonNode shown = json(get("/api/transactions/" + transactionId, "Authorization", auth)).path("data").path("account");
        assertThat(shown.path("accountSuffix").asText()).isEqualTo(digits);

        HttpResponse<String> restored = post("/api/accounts/" + id + "/restore", "", "Authorization", auth);

        assertThat(restored.statusCode()).as(restored.body()).isEqualTo(200);
        JsonNode account = json(restored).path("data");
        assertThat(account.path("currentBalance").decimalValue()).isEqualByComparingTo("140");
        assertThat(account.path("bankCode").asText()).isEqualTo("KOTAK");
        assertThat(account.path("accountSuffix").asText()).isEqualTo(digits);
        assertThat(ids(get("/api/accounts", "Authorization", auth))).contains(id);
        assertThat(ids(get("/api/accounts?deleted=true", "Authorization", auth))).doesNotContain(id);
        assertThat(put("/api/accounts/" + id, "{\"currentBalance\":140}", "Authorization", auth).statusCode()).isEqualTo(200);

        delete("/api/transactions/" + transactionId, "Authorization", auth);
    }

    @Test
    void anActiveAccount_aMissingOne_andSomeoneElsesAreNotFound() {
        String id = bank("CUB", freshDigits());

        assertThat(post("/api/accounts/" + id + "/restore", "", "Authorization", auth).statusCode()).isEqualTo(404);
        assertThat(post("/api/accounts/not-an-account/restore", "", "Authorization", auth).statusCode()).isEqualTo(404);
        assertThat(post("/api/accounts/" + id + "/restore", "").statusCode()).isEqualTo(401);
    }

    @Test
    void digitsTakenInTheMeantime_blockTheRestore() {
        String digits = freshDigits();
        String id = bank("IDBI", digits);
        delete("/api/accounts/" + id, "Authorization", auth);
        // the digits are free while it is deleted
        String taker = bank("AXIS", digits);

        HttpResponse<String> blocked = post("/api/accounts/" + id + "/restore", "", "Authorization", auth);

        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked).path("error").path("code").asText()).isEqualTo("DIGITS_IN_USE");
        assertThat(blocked.body()).doesNotContain(digits);
        assertThat(ids(get("/api/accounts?deleted=true", "Authorization", auth))).contains(id);

        delete("/api/accounts/" + taker, "Authorization", auth);
        assertThat(post("/api/accounts/" + id + "/restore", "", "Authorization", auth).statusCode()).isEqualTo(200);
    }

    @Test
    void addingAgainTheSameBankAndDigitsOfADeletedAccount_pointsToTheDeletedOne() {
        String digits = freshDigits();
        String id = bank("KVB", digits);
        delete("/api/accounts/" + id, "Authorization", auth);

        HttpResponse<String> again = post("/api/accounts",
                "{\"type\":\"BANK\",\"bankCode\":\"KVB\",\"accountSuffix\":\"" + digits + "\",\"currentBalance\":0}",
                "Authorization", auth);

        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(json(again).path("error").path("code").asText()).isEqualTo("DELETED_ACCOUNT_EXISTS");
        assertThat(json(again).path("error").path("details").path("accountId").asText()).isEqualTo(id);
        assertThat(again.body()).doesNotContain(digits);
        // nothing was created, and the deleted account restores as before
        assertThat(post("/api/accounts/" + id + "/restore", "", "Authorization", auth).statusCode()).isEqualTo(200);
    }

    @Test
    void theSameDigitsAtAnotherBank_areNotTheSameAccount() {
        String digits = freshDigits();
        String id = bank("KVB", digits);
        delete("/api/accounts/" + id, "Authorization", auth);

        String other = bank("DCB", digits);

        assertThat(other).isNotBlank();
    }

    @Test
    void aNameTakenInTheMeantime_blocksTheRestore_andALaterRenameClearsIt() {
        String name = "wallet-" + freshDigits();
        String id = wallet(name);
        delete("/api/accounts/" + id, "Authorization", auth);
        // a deleted account no longer holds its name
        String taker = wallet(name);

        HttpResponse<String> blocked = post("/api/accounts/" + id + "/restore", "", "Authorization", auth);
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked).path("error").path("code").asText()).isEqualTo("NAME_IN_USE");

        assertThat(put("/api/accounts/" + taker, "{\"name\":\"" + name + " 2\"}", "Authorization", auth).statusCode()).isEqualTo(200);
        assertThat(post("/api/accounts/" + id + "/restore", "", "Authorization", auth).statusCode()).isEqualTo(200);
    }

    @Test
    void twoAccountsAtOneListedBank_canBothBeRestored() {
        String first = bank("BANDHAN", freshDigits());
        String second = bank("BANDHAN", freshDigits());
        delete("/api/accounts/" + first, "Authorization", auth);
        delete("/api/accounts/" + second, "Authorization", auth);

        assertThat(post("/api/accounts/" + first + "/restore", "", "Authorization", auth).statusCode()).isEqualTo(200);
        assertThat(post("/api/accounts/" + second + "/restore", "", "Authorization", auth).statusCode()).isEqualTo(200);
    }

    @Test
    void anOlderDeletedAccount_withoutDigits_stillRestores() {
        String id = bank("PSB", freshDigits());
        delete("/api/accounts/" + id, "Authorization", auth);
        jdbc.update("UPDATE accounts SET account_suffix = NULL, card_suffixes = '' WHERE id = ?", id);

        HttpResponse<String> restored = post("/api/accounts/" + id + "/restore", "", "Authorization", auth);

        assertThat(restored.statusCode()).as(restored.body()).isEqualTo(200);
        assertThat(json(restored).path("data").path("accountSuffix").isNull()).isTrue();
    }

    private String bank(String code, String digits) {
        return idOf(post("/api/accounts", "{\"type\":\"BANK\",\"bankCode\":\"" + code + "\",\"accountSuffix\":\"" + digits
                + "\",\"currentBalance\":100}", "Authorization", auth));
    }

    private String wallet(String name) {
        return idOf(post("/api/accounts", "{\"type\":\"WALLET\",\"name\":\"" + name + "\",\"currentBalance\":0}",
                "Authorization", auth));
    }

    private String idOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String id = json(response).path("data").path("id").asText();
        created.add(id);
        return id;
    }

    private List<String> ids(HttpResponse<String> response) {
        List<String> ids = new ArrayList<>();
        json(response).path("data").path("accounts").forEach(a -> ids.add(a.path("id").asText()));
        return ids;
    }

    private JsonNode find(HttpResponse<String> response, String id) {
        for (JsonNode account : json(response).path("data").path("accounts")) {
            if (id.equals(account.path("id").asText())) {
                return account;
            }
        }
        throw new AssertionError("not listed");
    }
}
