package dev.oseer.dashboard;

/**
 * Plain words for the check and role codes a person meets on vendor cards, the board and a
 * stopped run, with the code kept beside them for searching ("sign-in needed: run the CLI once
 * and log in (check_auth_required)"). One definition, prepended to each script that shows codes;
 * it assigns once, so including it twice is harmless. Texts come from Messages, so they follow
 * the page language.
 */
final class CodeTextUi {
    private CodeTextUi() {}

    static final String JS = "window.oseerCodeText=window.oseerCodeText||(()=>{const T={"
            + "check_auth_required:'{{t:code.check_auth_required}}',"
            + "check_quota_exhausted:'{{t:code.check_quota_exhausted}}',"
            + "check_command_failed:'{{t:code.check_command_failed}}',"
            + "check_command_unavailable:'{{t:code.check_command_unavailable}}',"
            + "check_timeout:'{{t:code.check_timeout}}',"
            + "check_no_pong:'{{t:code.check_no_pong}}',"
            + "check_output_limit:'{{t:code.check_output_limit}}',"
            + "role_api_auth_invalid:'{{t:code.role_api_auth_invalid}}',"
            + "role_api_output_truncated:'{{t:code.role_api_output_truncated}}',"
            + "role_api_rate_limited:'{{t:code.role_api_rate_limited}}',"
            + "role_api_credits_exhausted:'{{t:code.role_api_credits_exhausted}}',"
            + "role_api_context_exceeded:'{{t:code.role_api_context_exceeded}}',"
            + "role_api_response_unreadable:'{{t:code.role_api_response_unreadable}}',"
            + "harness_coding_unproven:'{{t:code.harness_coding_unproven}}',"
            + "profile_unverified:'{{t:code.profile_unverified}}'"
            + "};return c=>c&&T[c]?T[c]+' ('+c+')':String(c??'')})();\n";
}
