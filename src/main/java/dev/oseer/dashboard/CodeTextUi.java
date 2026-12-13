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
            + "profile_unverified:'{{t:code.profile_unverified}}',"
            + "model_check_failed:'{{t:code.model_check_failed}}',"
            + "model_selection_unavailable:'{{t:code.model_selection_unavailable}}',"
            + "role_api_model_or_parameter_unsupported:'{{t:code.role_api_model_or_parameter_unsupported}}',"
            + "executable_not_found:'{{t:code.executable_not_found}}',"
            + "vendor_protocol_failed:'{{t:code.vendor_protocol_failed}}',"
            + "vendor_call_failed:'{{t:code.vendor_call_failed}}',"
            + "check_orca_failed:'{{t:code.check_orca_failed}}',"
            + "stopped_before_first_step:'{{t:code.stopped_before_first_step}}',"
            + "controller_interrupted:'{{t:code.controller_interrupted}}',"
            + "visual_qa_unavailable:'{{t:code.visual_qa_unavailable}}',"
            + "ready_for_human:'{{t:code.ready_for_human}}',"
            + "not_reached:'{{t:code.not_reached}}',"
            + "did_not_pass:'{{t:code.did_not_pass}}',"
            + "visual_qa_failed:'{{t:code.visual_qa_failed}}'"
            + "};window.oseerCodeKnown=c=>!!(c&&T[c]);return c=>c&&T[c]?T[c]+' ('+c+')':String(c??'')})();\n";
}
