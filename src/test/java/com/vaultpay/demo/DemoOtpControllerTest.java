package com.vaultpay.demo;

import com.vaultpay.utils.exception.CustomExceptionHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DemoOtpControllerTest {

    @ParameterizedTest
    @ValueSource(strings = {"signup", "password-reset"})
    void verifiesTheIssuedCodeOnlyOnceAndOnlyForItsScenario(String scenario) throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DemoOtpController())
                .setControllerAdvice(new CustomExceptionHandler()).build();
        String root = "/api/v1/users/public/demo-otp/";
        String started = mvc.perform(post(root + scenario + "/start"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        var issued = new ObjectMapper().readTree(started).path("data");
        String otp = issued.path("otp").asText();
        assertThat(otp).matches("[0-9]{6}");
        String body = """
                {"challengeId":"%s","otp":"%s"}
                """.formatted(issued.path("challengeId").asText(), otp);
        String other = scenario.equals("signup") ? "password-reset" : "signup";
        mvc.perform(post(root + other + "/verify").contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post(root + scenario + "/verify").contentType("application/json").content(body))
                .andExpect(status().isOk());
        mvc.perform(post(root + scenario + "/verify").contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
    }
}
